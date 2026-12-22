use crate::net::{bind_udp, parse_ipv4};
use crate::Job;
use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::thread;
use std::time::{Duration, Instant};

const COOKIE: [u8; 4] = [0x63, 0x82, 0x53, 0x63];
const DISCOVER: u8 = 1;
const OFFER: u8 = 2;
const REQUEST: u8 = 3;
const ACK: u8 = 5;
const INFORM: u8 = 8;
/// PXE 2.1 directed boot queries arrive on their own port.
const QUERY_PORT: u16 = 4011;
/// How long a forwarded request waits for the answer of the DHCP server.
const RELAY_TIMEOUT: Duration = Duration::from_secs(3);

/// A client request that was forwarded to the real DHCP server.
struct Relay {
    /// Transaction id, so the answer can be matched to the request.
    xid: u32,
    /// Hardware address of the client.
    mac: [u8; 6],
    /// Server identifier of the real DHCP server (option 54).
    server_id: [u8; 4],
    /// Boot file to advertise to the client.
    boot_file: String,
    /// The client speaks UEFI HTTP boot.
    http_boot: bool,
    /// Client architecture (option 93) and friends, echoed back.
    arch: Option<Vec<u8>>,
    net_arch: Option<Vec<u8>>,
    client_arch: Option<Vec<u8>>,
    /// The message type of the request that started this relay.
    message: u8,
    /// When the request was forwarded.
    created: Instant,
    /// Set once the ProxyDHCP fallback offer was sent.
    fallback: bool,
    /// Set once the DHCP server answered and the reply was relayed.
    answered: bool,
    /// The fixed header of the request (hardware type and length, hops,
    /// transaction id, seconds, flags and client address), copied into the
    /// ProxyDHCP offer the way a real server would.
    header: [u8; 16],
    /// The client identifier of the request (option 61).
    client_id: Option<Vec<u8>>,
}

/// Serves the PXE boot options.
///
/// In proxy mode the phone works as a DHCP relay agent: the request of the
/// client is forwarded to the router with the phone address in "giaddr", so
/// the router answers the phone and not the client. The phone then adds the
/// boot file options to that answer and relays it to the client. The address
/// still comes from the router (no conflict with its pool), while the client
/// only ever talks to the phone.
///
/// In full mode the phone hands out the addresses itself.
pub fn serve(job: Job) {
    let socket = match bind_udp(&job.iface, job.dhcp_port) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("dhcp: bind failed: {err}");
            return;
        }
    };
    // A second socket forwards the client requests to the router. It is bound
    // to the advertised interface so the request leaves through the Wi-Fi
    // link even when the phone has a cellular default route.
    let upstream = match bind_udp(&job.route_iface, 0) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("dhcp: forward socket failed: {err}");
            return;
        }
    };
    if let Ok(query) = bind_udp(&job.iface, QUERY_PORT) {
        let shared = job.clone();
        thread::spawn(move || query_loop(query, shared));
    }
    // Prove the UDP receive path works without waiting for a PC: one short
    // non-DHCP datagram to our own port, which Linux loops back to local
    // listeners. It is marked so it cannot be mistaken for a client.
    self_test(&job.iface, job.dhcp_port, &job.ip);
    let _ = socket.set_read_timeout(Some(Duration::from_millis(400)));
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    let mut pending: HashMap<u32, Relay> = HashMap::new();
    loop {
        let (len, from) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) if err.kind() == io::ErrorKind::WouldBlock || err.kind() == io::ErrorKind::TimedOut => {
                expire_relays(&mut pending, &job, &socket);
                continue;
            }
            Err(err) => {
                eprintln!("dhcp: receive failed: {err}");
                return;
            }
        };
        if len < 240 {
            if len < 4 || &buffer[..4] != b"ISOD" {
                eprintln!("dhcp: ignored short packet ({len} bytes)");
            }
            continue;
        }
        let packet = &buffer[..len];
        if packet[236..240] != COOKIE {
            continue;
        }
        if packet[0] == 2 {
            // An answer of the real DHCP server, relayed to the client.
            handle_server_reply(packet, &mut pending, &job, &socket);
            continue;
        }
        if packet[0] != 1 {
            continue;
        }
        // Ignore our own traffic: the DHCP client of the phone and the copy
        // of the forwarded request that the broadcast loop hands back.
        if let Some(phone) = parse_ipv4(&job.ip) {
            if from.ip() == Ipv4Addr::from(phone) {
                continue;
            }
        }
        if let Some(mac) = job.mac {
            if packet[28..34] == mac {
                continue;
            }
        }
        handle_client_request(packet, &job, &mut pending, &mut leases, &upstream, &socket);
    }
}

/// PXE 2.1 directed boot queries (port 4011).
fn query_loop(socket: UdpSocket, job: Job) {
    self_test(&job.iface, QUERY_PORT, &job.ip);
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    loop {
        let (len, peer) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return,
        };
        if len < 240 {
            continue;
        }
        eprintln!("dhcp: directed query ({len} bytes) from {peer}");
        if let Some(reply) = build_reply(&buffer[..len], &job, true, &mut leases) {
            // The answer goes back to the endpoint the client used, not to
            // port 4011: the client waits on the socket it sent from.
            let _ = socket.send_to(&reply, peer);
        }
    }
}

/// Handles a request of a booting client.
fn handle_client_request(
    packet: &[u8],
    job: &Job,
    pending: &mut HashMap<u32, Relay>,
    leases: &mut HashMap<[u8; 6], [u8; 4]>,
    upstream: &UdpSocket,
    socket: &UdpSocket,
) {
    let options = parse_options(&packet[240..]);
    let message = match options.get(&53).and_then(|value| value.first()).copied() {
        Some(message) => message,
        None => return,
    };
    if message != DISCOVER && message != REQUEST && message != INFORM {
        return;
    }
    let class = options
        .get(&60)
        .map(|value| String::from_utf8_lossy(value).to_uppercase())
        .unwrap_or_default();
    let is_pxe = class.contains("PXECLIENT") || options.contains_key(&93);
    let is_http = class.contains("HTTPCLIENT");
    let full = job.dhcp_mode == "full";
    if !is_pxe && !is_http && !full {
        eprintln!("dhcp: ignored non-PXE client (class={class})");
        return;
    }
    let mut mac = [0u8; 6];
    mac.copy_from_slice(&packet[28..34]);
    let xid = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
    let boot_file = boot_file(&options, job, is_http);
    let client_id = options
        .get(&61)
        .map(|value| String::from_utf8_lossy(value).to_string())
        .unwrap_or_default();
    eprintln!(
        "dhcp: recv {} mac={} arch={:?} class={} id={} boot={}",
        message_name(message),
        hex_mac(&mac),
        options
            .get(&93)
            .filter(|value| value.len() >= 2)
            .map(|value| u16::from_be_bytes([value[0], value[1]])),
        class,
        client_id,
        boot_file
    );
    if full {
        // The phone hands out the addresses itself.
        if let Some(reply) = build_reply(packet, job, false, leases) {
            let _ = socket.send_to(&reply, target(packet));
        }
        return;
    }
    // Proxy mode: two answers at once.
    //
    // The ProxyDHCP offer carries the boot parameters without an address.
    // Old PXE option ROMs (the Intel UNDI for example) merge them into the
    // lease the router made, so they learn that the phone is the boot
    // server. Without that offer they keep the lease of the router, do not
    // know where the boot file lives and never ask for it at all.
    //
    // The relayed answer of the router is for clients that do not support
    // ProxyDHCP: they get a normal lease that carries the boot options.
    let mut relay = Relay {
        xid,
        mac,
        // The REQUEST of the client carries the same transaction id as its
        // DISCOVER, so the server id the router already gave us survives.
        server_id: pending.get(&xid).map(|old| old.server_id).unwrap_or([0, 0, 0, 0]),
        boot_file,
        http_boot: is_http,
        arch: options.get(&93).cloned(),
        net_arch: options.get(&94).cloned(),
        client_arch: options.get(&97).cloned(),
        message,
        created: Instant::now(),
        fallback: false,
        answered: false,
        header: {
            let mut header = [0u8; 16];
            header.copy_from_slice(&packet[1..17]);
            header
        },
        client_id: options.get(&61).cloned(),
    };
    if message == DISCOVER {
        let offer = build_proxy_offer(&relay, job);
        eprintln!("dhcp: proxy offer for the client (boot={})", relay.boot_file);
        let _ = socket.send_to(&offer, SocketAddrV4::new(Ipv4Addr::BROADCAST, 68));
    }
    forward_request(packet, job, &mut relay, upstream);
    pending.insert(xid, relay);
}

/// Forwards a client request to the real DHCP server as a relayed request.
fn forward_request(packet: &[u8], job: &Job, relay: &mut Relay, upstream: &UdpSocket) {
    let mut forward = packet.to_vec();
    // giaddr: the phone acts as a relay agent, so the router answers the
    // phone on port 67 instead of the client.
    if let Some(phone) = parse_ipv4(&job.ip) {
        forward[24..28].copy_from_slice(&phone);
    }
    // The client picked the phone as its server, but the real server only
    // accepts a request that names it, so put its identifier back.
    let server_id = if relay.server_id != [0, 0, 0, 0] {
        Some(relay.server_id)
    } else {
        job.upstream.map(|ip| ip.octets())
    };
    match server_id {
        Some(id) => set_option(&mut forward, 54, &id),
        None => remove_option(&mut forward, 54),
    };
    let mut sent = false;
    if let Some(server) = job.upstream {
        if upstream.send_to(&forward, SocketAddrV4::new(server, 67)).is_ok() {
            sent = true;
        }
    }
    if !sent {
        // Without a known server the broadcast reaches the router as well.
        let _ = upstream.send_to(&forward, SocketAddrV4::new(Ipv4Addr::BROADCAST, 67));
    }
    eprintln!(
        "dhcp: forwarded {} upstream (giaddr={})",
        message_name(relay.message),
        dotted(&forward[24..28])
    );
}

/// Relays the answer of the real DHCP server to the client, with the boot
/// file options added.
fn handle_server_reply(
    packet: &[u8],
    pending: &mut HashMap<u32, Relay>,
    job: &Job,
    socket: &UdpSocket,
) {
    let xid = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
    let options = parse_options(&packet[240..]);
    let message = match options.get(&53).and_then(|value| value.first()).copied() {
        Some(message) => message,
        None => return,
    };
    if message != OFFER && message != ACK {
        return;
    }
    let relay = match pending.get_mut(&xid) {
        Some(relay) => relay,
        None => return,
    };
    if packet[28..34] != relay.mac {
        return;
    }
    if let Some(id) = options.get(&54) {
        if id.len() == 4 {
            relay.server_id = [id[0], id[1], id[2], id[3]];
        }
    }
    // The router answered, so no ProxyDHCP fallback is needed any more.
    relay.answered = true;
    let reply = build_client_reply(packet, relay, job);
    eprintln!(
        "dhcp: relayed {} to the client (router={} boot={})",
        message_name(message),
        dotted(&relay.server_id),
        relay.boot_file
    );
    let _ = socket.send_to(&reply, SocketAddrV4::new(Ipv4Addr::BROADCAST, 68));
}

/// Builds the answer the client gets: the lease of the router plus the boot
/// file options of the phone.
fn build_client_reply(server: &[u8], relay: &Relay, job: &Job) -> Vec<u8> {
    let phone = parse_ipv4(&job.ip).unwrap_or([0, 0, 0, 0]);
    let mut out = server.to_vec();
    // The phone is the TFTP server of the boot file.
    out[20..24].copy_from_slice(&phone);
    // The client has to see a direct answer, not a relayed one.
    out[24..28].copy_from_slice(&[0, 0, 0, 0]);
    // The legacy "file" field of the boot file name.
    let name = relay.boot_file.as_bytes();
    let name_len = name.len().min(127);
    for byte in out[108..236].iter_mut() {
        *byte = 0;
    }
    out[108..108 + name_len].copy_from_slice(&name[..name_len]);
    let mut options = parse_option_list(&out[240..]);
    options.retain(|(code, _)| !matches!(*code, 43 | 54 | 60 | 66 | 67 | 93 | 94 | 97));
    // The phone is the server the client talks to, the router only lends the
    // address.
    options.push((54, phone.to_vec()));
    if !relay.http_boot {
        options.push((66, phone.to_vec()));
    }
    options.push((67, name.to_vec()));
    options.push((
        60,
        if relay.http_boot {
            b"HTTPClient".to_vec()
        } else {
            b"PXEClient".to_vec()
        },
    ));
    if let Some(value) = &relay.arch {
        options.push((93, value.clone()));
    }
    if let Some(value) = &relay.net_arch {
        options.push((94, value.clone()));
    }
    if let Some(value) = &relay.client_arch {
        options.push((97, value.clone()));
    }
    rebuild_options(&mut out, &options);
    out
}

/// The ProxyDHCP fallback: a client that supports proxy DHCP merges the boot
/// file options into the lease the router made. Used when the router did not
/// answer the forwarded request.
fn build_proxy_offer(relay: &Relay, job: &Job) -> Vec<u8> {
    let phone = parse_ipv4(&job.ip).unwrap_or([0, 0, 0, 0]);
    let mut reply = vec![0u8; 240];
    reply[0] = 2; // BOOTREPLY
    // The header of the request: hardware type and length, transaction id,
    // the broadcast flag and the address the client already has.
    reply[1..17].copy_from_slice(&relay.header);
    reply[4..8].copy_from_slice(&relay.xid.to_be_bytes());
    reply[20..24].copy_from_slice(&phone); // siaddr: the phone is the boot server
    reply[28..34].copy_from_slice(&relay.mac);
    reply[236..240].copy_from_slice(&COOKIE);
    let name = relay.boot_file.as_bytes();
    let name_len = name.len().min(127);
    reply[108..108 + name_len].copy_from_slice(&name[..name_len]);
    let mut payload: Vec<u8> = Vec::new();
    push_option(&mut payload, 53, &[OFFER]);
    push_option(&mut payload, 54, &phone);
    // The client identifier has to come back unchanged: a client that sent
    // one discards an offer that does not carry it.
    if let Some(client_id) = &relay.client_id {
        push_option(&mut payload, 61, client_id);
    }
    if !relay.http_boot {
        push_option(&mut payload, 66, &phone);
    }
    push_option(&mut payload, 67, name);
    push_option(&mut payload, 60, if relay.http_boot { b"HTTPClient" } else { b"PXEClient" });
    if let Some(value) = &relay.arch {
        push_option(&mut payload, 93, value);
    }
    if let Some(value) = &relay.net_arch {
        push_option(&mut payload, 94, value);
    }
    if let Some(value) = &relay.client_arch {
        push_option(&mut payload, 97, value);
    }
    reply.extend_from_slice(&payload);
    reply.push(255);
    reply
}

/// Sends the ProxyDHCP fallback for requests the router never answered.
fn expire_relays(pending: &mut HashMap<u32, Relay>, job: &Job, socket: &UdpSocket) {
    let expired: Vec<u32> = pending
        .iter()
        .filter(|(_, relay)| !relay.fallback && !relay.answered && relay.created.elapsed() > RELAY_TIMEOUT)
        .map(|(xid, _)| *xid)
        .collect();
    for xid in expired {
        if let Some(relay) = pending.get_mut(&xid) {
            relay.fallback = true;
            let reply = build_proxy_offer(relay, job);
            eprintln!(
                "dhcp: the DHCP server did not answer, sending a ProxyDHCP offer"
            );
            let _ = socket.send_to(&reply, SocketAddrV4::new(Ipv4Addr::BROADCAST, 68));
        }
    }
}

/// Builds a reply for the full DHCP mode and for the directed PXE queries.
fn build_reply(
    request: &[u8],
    job: &Job,
    directed: bool,
    leases: &mut HashMap<[u8; 6], [u8; 4]>,
) -> Option<Vec<u8>> {
    if request.len() < 240 || request[0] != 1 {
        return None;
    }
    if request[236..240] != COOKIE {
        return None;
    }
    let options = parse_options(&request[240..]);
    let message = *options.get(&53)?.first()?;
    if message != DISCOVER && message != REQUEST && message != INFORM {
        return None;
    }
    let ciaddr = &request[12..16];
    let configured = ciaddr != [0, 0, 0, 0];
    let full = job.dhcp_mode == "full";
    let class = options
        .get(&60)
        .map(|value| String::from_utf8_lossy(value).to_uppercase())
        .unwrap_or_default();
    let is_pxe = class.contains("PXECLIENT") || options.contains_key(&93);
    let is_http = class.contains("HTTPCLIENT");
    if !is_pxe && !is_http && !full && !directed {
        eprintln!("dhcp: ignored non-PXE client (class={class})");
        return None;
    }
    // The boot item of a boot server query is echoed back unchanged.
    let boot_item = options.get(&43).cloned();
    let boot_file = boot_file(&options, job, is_http);
    let server = parse_ipv4(&job.ip)?;
    let assigned = if full {
        let mut mac = [0u8; 6];
        mac.copy_from_slice(&request[28..34]);
        let ip = match leases.get(&mac) {
            Some(ip) => *ip,
            None => {
                let candidate = allocate(&server, leases);
                leases.insert(mac, candidate);
                candidate
            }
        };
        Some(ip)
    } else {
        None
    };
    let reply_type = if message == DISCOVER { OFFER } else { ACK };
    eprintln!(
        "dhcp: -> {} mode={} boot={}",
        reply_name(reply_type),
        if full { "full" } else { "proxy" },
        boot_file
    );

    let mut reply = vec![0u8; 240];
    reply[0] = 2; // BOOTREPLY
    reply[1] = request[1]; // hardware type
    reply[2] = request[2]; // hardware length
    reply[4..8].copy_from_slice(&request[4..8]); // transaction id
    reply[8..10].copy_from_slice(&request[8..10]); // seconds
    reply[10..12].copy_from_slice(&request[10..12]); // flags
    reply[12..16].copy_from_slice(ciaddr);
    if let Some(ip) = assigned {
        reply[16..20].copy_from_slice(&ip);
    } else if configured {
        // The boot server acknowledges the address the client already has.
        reply[16..20].copy_from_slice(ciaddr);
    }
    reply[20..24].copy_from_slice(&server); // siaddr
    reply[28..44].copy_from_slice(&request[28..44]); // chaddr
    let name = boot_file.as_bytes();
    let name_len = name.len().min(127);
    reply[108..108 + name_len].copy_from_slice(&name[..name_len]); // legacy boot file
    reply[236..240].copy_from_slice(&COOKIE);

    let mut payload: Vec<u8> = Vec::new();
    push_option(&mut payload, 53, &[reply_type]);
    push_option(&mut payload, 54, &server); // server identifier
    if full {
        push_option(&mut payload, 1, &[255, 255, 255, 0]); // subnet mask
        push_option(&mut payload, 3, &server); // router = the phone
        push_option(&mut payload, 6, &[8, 8, 8, 8]); // DNS
        push_option(&mut payload, 51, &[0, 0, 14, 16]); // 1 h lease
    }
    if let Some(client_id) = options.get(&61) {
        push_option(&mut payload, 61, client_id);
    }
    if !is_http {
        push_option(&mut payload, 66, &server); // tftp server name
    }
    push_option(&mut payload, 67, name); // boot file name / HTTP-boot URI
    let vendor_class: &[u8] = if is_http { b"HTTPClient" } else { b"PXEClient" };
    push_option(&mut payload, 60, vendor_class);
    for code in [93u8, 94, 97] {
        if let Some(value) = options.get(&code) {
            push_option(&mut payload, code, value);
        }
    }
    if let Some(item) = boot_item {
        // PXE 2.1 boot server answer: report the address the client
        // already has and never grant a lease.
        reply[16..20].copy_from_slice(ciaddr);
        reply[12..16].copy_from_slice(&[0, 0, 0, 0]);
        // The boot item is echoed back inside the vendor option.
        let mut vendor = vec![71, item.len() as u8];
        vendor.extend_from_slice(&item);
        vendor.push(255);
        push_option(&mut payload, 43, &vendor);
    }
    reply.extend_from_slice(&payload);
    reply.push(255);
    Some(reply)
}

/// Picks the boot file. A client that already runs iPXE takes the script URL
/// directly, a UEFI HTTP Boot client needs a full http:// URI, everyone else
/// gets the iPXE loader for its architecture over TFTP.
fn boot_file(options: &HashMap<u8, Vec<u8>>, job: &Job, http_boot: bool) -> String {
    let base = format!("http://{}:{}", job.ip, job.http_port);
    if !job.boot_file.is_empty() {
        let f = job.boot_file.clone();
        if http_boot && !f.starts_with("http://") && !f.starts_with("https://") {
            return format!("{}/{}", base, f.trim_start_matches('/'));
        }
        return f;
    }
    let ipxe_hint = options.contains_key(&175)
        || options
            .get(&77)
            .map(|value| String::from_utf8_lossy(value).to_lowercase().contains("ipxe"))
            .unwrap_or(false);
    if ipxe_hint {
        return format!("{base}/boot.ipxe");
    }
    if http_boot {
        // HTTPClient vendor class carries its own 5-digit arch code:
        // 00016 = x86-64, 00019 = aarch64. Parse it out of option 60.
        let http_arch = options
            .get(&60)
            .and_then(|v| std::str::from_utf8(v).ok())
            .and_then(|v| {
                v.split(':')
                    .find(|p| p.len() == 5 && p.chars().all(|c| c.is_ascii_digit()))
            })
            .unwrap_or("00016");
        let efi = if http_arch == "00019" { "ipxe-arm64.efi" } else { "ipxe-x86_64.efi" };
        return format!("{base}/{efi}");
    }
    let arch = options
        .get(&93)
        .filter(|value| value.len() >= 2)
        .map(|value| u16::from_be_bytes([value[0], value[1]]));
    match arch {
        Some(0) => "undionly.kpxe".to_string(),
        Some(6) => "ipxe-x86_32.efi".to_string(),
        Some(7) | Some(9) => "ipxe-x86_64.efi".to_string(),
        Some(11) => "ipxe-arm64.efi".to_string(),
        _ => "ipxe-x86_64.efi".to_string(),
    }
}

/// First free address in the server's /24 that nobody holds yet.
fn allocate(server: &[u8; 4], leases: &HashMap<[u8; 6], [u8; 4]>) -> [u8; 4] {
    for last in 100..=200u8 {
        let candidate = [server[0], server[1], server[2], last];
        if candidate != *server && !leases.values().any(|ip| *ip == candidate) {
            return candidate;
        }
    }
    [server[0], server[1], server[2], 100]
}

/// Sends one short non-DHCP datagram to our own listening port at startup.
/// The payload is deliberately too short to parse as DHCP, so the receive
/// loop drops it without sending a fake OFFER onto the network.
fn self_test(iface: &str, port: u16, ip: &str) {
    let probe = match bind_udp(iface, 0) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("dhcp: self-test probe failed: {err}");
            return;
        }
    };
    let payload = b"ISODROID_SELFTEST";
    let _ = probe.send_to(payload, SocketAddrV4::new(Ipv4Addr::BROADCAST, port));
    if let Ok(address) = ip.parse::<Ipv4Addr>() {
        let _ = probe.send_to(payload, SocketAddrV4::new(address, port));
    }
    eprintln!("dhcp: self-test probe sent on port {port}");
}

/// The reply goes to the client when it already has an address, otherwise it
/// is broadcast: the ARP entry of a booting PC does not exist yet.
fn target(request: &[u8]) -> SocketAddrV4 {
    let ciaddr = &request[12..16];
    if ciaddr != [0, 0, 0, 0] {
        return SocketAddrV4::new(Ipv4Addr::new(ciaddr[0], ciaddr[1], ciaddr[2], ciaddr[3]), 68);
    }
    SocketAddrV4::new(Ipv4Addr::BROADCAST, 68)
}

fn message_name(code: u8) -> &'static str {
    match code {
        DISCOVER => "DISCOVER",
        OFFER => "OFFER",
        REQUEST => "REQUEST",
        ACK => "ACK",
        INFORM => "INFORM",
        _ => "OTHER",
    }
}

fn reply_name(code: u8) -> &'static str {
    if code == OFFER { "OFFER" } else { "ACK" }
}

fn hex_mac(raw: &[u8]) -> String {
    raw.iter()
        .map(|b| format!("{b:02x}"))
        .collect::<Vec<_>>()
        .join(":")
}

fn dotted(raw: &[u8]) -> String {
    raw.iter().map(|b| b.to_string()).collect::<Vec<_>>().join(".")
}

/// The options of a packet, the last value of a repeated option wins.
fn parse_options(raw: &[u8]) -> HashMap<u8, Vec<u8>> {
    let mut options: HashMap<u8, Vec<u8>> = HashMap::new();
    for (code, value) in parse_option_list(raw) {
        options.insert(code, value);
    }
    options
}

/// The options of a packet in the order they appear.
fn parse_option_list(raw: &[u8]) -> Vec<(u8, Vec<u8>)> {
    let mut out: Vec<(u8, Vec<u8>)> = Vec::new();
    let mut index = 0;
    while index < raw.len() {
        let code = raw[index];
        index += 1;
        if code == 255 {
            break;
        }
        if code == 0 {
            continue;
        }
        if index >= raw.len() {
            break;
        }
        let len = raw[index] as usize;
        index += 1;
        if index + len > raw.len() {
            break;
        }
        out.push((code, raw[index..index + len].to_vec()));
        index += len;
    }
    out
}

/// Rebuilds the option part of a packet, the fixed part stays untouched.
fn rebuild_options(packet: &mut Vec<u8>, options: &[(u8, Vec<u8>)]) {
    packet.truncate(240);
    for (code, value) in options {
        if value.is_empty() || value.len() > 255 {
            continue;
        }
        packet.push(*code);
        packet.push(value.len() as u8);
        packet.extend_from_slice(value);
    }
    packet.push(255);
}

/// Replaces one option of a packet.
fn set_option(packet: &mut Vec<u8>, code: u8, value: &[u8]) {
    let mut options = parse_option_list(&packet[240..]);
    options.retain(|(existing, _)| *existing != code);
    options.push((code, value.to_vec()));
    rebuild_options(packet, &options);
}

/// Drops one option of a packet.
fn remove_option(packet: &mut Vec<u8>, code: u8) {
    let mut options = parse_option_list(&packet[240..]);
    options.retain(|(existing, _)| *existing != code);
    rebuild_options(packet, &options);
}

fn push_option(packet: &mut Vec<u8>, code: u8, value: &[u8]) {
    if value.is_empty() || value.len() > 255 {
        return;
    }
    packet.push(code);
    packet.push(value.len() as u8);
    packet.extend_from_slice(value);
}