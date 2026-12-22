use crate::net::{bind_udp, parse_ipv4};
use crate::Job;
use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, UdpSocket};
use std::thread;

const COOKIE: [u8; 4] = [0x63, 0x82, 0x53, 0x63];
const DISCOVER: u8 = 1;
const OFFER: u8 = 2;
const REQUEST: u8 = 3;
const ACK: u8 = 5;
const INFORM: u8 = 8;
/// PXE 2.1 directed boot queries arrive on their own port.
const QUERY_PORT: u16 = 4011;
/// The sub option inside option 43 that carries the PXE boot item.
const BOOT_ITEM: u8 = 71;

/// Where an answer is sent to.
enum Target {
    /// Every client of the local network.
    Broadcast,
    /// The client that owns this address already.
    Unicast(Ipv4Addr),
    /// The endpoint the request came from.
    Source(SocketAddr),
}

/// Serves the PXE boot options.
///
/// The phone works as a ProxyDHCP server: the router of the network keeps
/// handing out the addresses, the phone only adds the boot parameters that
/// tell the client where to get the boot file from. A client that asks for
/// boot information (option 43) or uses the directed PXE 2.1 query on port
/// 4011 is answered with the boot parameters as well.
///
/// The wire format follows the reference implementation of NetBoot
/// (sky22333/netboot-android) closely. The option ROMs of the vendors are
/// strict here: a boot item that is not written back the way the PXE 2.1
/// specification says makes them drop the answer and never download the
/// boot file at all.
pub fn serve(job: Job) {
    // The socket is pinned to the Wi-Fi link: the broadcast of a booting PC
    // has to reach it and the answers have to leave through the same network
    // the request came from, even when the phone has a cellular default route.
    let device = if job.iface.is_empty() {
        job.route_iface.clone()
    } else {
        job.iface.clone()
    };
    let socket = match bind_udp(&device, job.dhcp_port) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("dhcp: bind failed: {err}");
            return;
        }
    };
    if let Ok(query) = bind_udp(&device, QUERY_PORT) {
        let shared = job.clone();
        thread::spawn(move || query_loop(query, shared));
    }
    // Prove that the receive path works without waiting for a PC: one short
    // non-DHCP datagram to our own port, which Linux loops back to local
    // listeners. It is marked so it cannot be mistaken for a client.
    self_test(&device, job.dhcp_port, &job.ip);
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    loop {
        let (len, from) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => {
                eprintln!("dhcp: receive failed: {err}");
                return;
            }
        };
        if let Some((reply, target)) = respond(&buffer[..len], &job, job.dhcp_port, from, &mut leases) {
            let destination = match target {
                Target::Broadcast => SocketAddr::from(SocketAddrV4::new(Ipv4Addr::BROADCAST, 68)),
                Target::Unicast(address) => SocketAddr::from(SocketAddrV4::new(address, 68)),
                Target::Source(address) => address,
            };
            let _ = socket.send_to(&reply, destination);
        }
    }
}

/// The directed PXE 2.1 boot queries on port 4011.
fn query_loop(socket: UdpSocket, job: Job) {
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
        if let Some((reply, _)) = respond(&buffer[..len], &job, QUERY_PORT, peer, &mut leases) {
            // The answer goes back to the endpoint the query used: the client
            // waits on the socket it sent from.
            let _ = socket.send_to(&reply, peer);
        }
    }
}

/// Builds the answer for a client request.
fn respond(
    request: &[u8],
    job: &Job,
    port: u16,
    from: SocketAddr,
    leases: &mut HashMap<[u8; 6], [u8; 4]>,
) -> Option<(Vec<u8>, Target)> {
    if request.len() < 240 || request[0] != 1 || request[236..240] != COOKIE {
        return None;
    }
    // A request that already came through a relay agent belongs to another
    // network and must not be answered here.
    if request[24..28] != [0, 0, 0, 0] {
        return None;
    }
    let options = match parse_options(&request[240..]) {
        Some(options) => options,
        None => return None,
    };
    let message = match options.get(&53).and_then(|value| value.first()) {
        Some(message) => *message,
        None => return None,
    };
    if message == 0 {
        return None;
    }
    // The hardware address of the client has to be there.
    let hardware_length = request[2] as usize;
    if hardware_length < 1 || hardware_length > 16 || 28 + hardware_length > request.len() {
        return None;
    }
    let class = options
        .get(&60)
        .map(|value| String::from_utf8_lossy(value).to_uppercase())
        .unwrap_or_default();
    let is_pxe = class.contains("PXECLIENT") || options.get(&93).map(|value| value.len() >= 2).unwrap_or(false);
    let is_http = class.contains("HTTPCLIENT");
    let full = job.dhcp_mode == "full";
    if !is_pxe && !is_http && !full {
        return None;
    }
    let server = parse_ipv4(&job.ip)?;
    if options.get(&53).map(|value| value.len() != 1).unwrap_or(true)
        || options.get(&54).map(|value| value.len() != 4).unwrap_or(false)
        || options.get(&50).map(|value| value.len() != 4).unwrap_or(false)
    {
        return None;
    }
    let selected = options
        .get(&54)
        .map(|value| Ipv4Addr::new(value[0], value[1], value[2], value[3]));
    let requested = options
        .get(&50)
        .map(|value| Ipv4Addr::new(value[0], value[1], value[2], value[3]));
    let ciaddr = Ipv4Addr::new(request[12], request[13], request[14], request[15]);
    let arch = options
        .get(&93)
        .filter(|value| value.len() >= 2)
        .map(|value| u16::from_be_bytes([value[0], value[1]]));
    let boot_file = boot_file(&options, job, is_http);

    eprintln!(
        "dhcp: <- {} mac={} arch={arch:?} class={} port={port}",
        message_name(message),
        hex_mac(&request[28..34]),
        class
    );

    // The PXE 2.1 boot item: the type and the layer of the boot menu.
    let mut boot_item: Option<[u8; 4]> = None;
    let mut boot_query = false;
    if (is_pxe || is_http) && (message == REQUEST || message == INFORM) {
        let (item, valid) = match options.get(&43) {
            Some(raw) => parse_pxe_boot_item(raw),
            None => (None, true),
        };
        if !valid {
            eprintln!("dhcp: ignored a request with an invalid boot item");
            return None;
        }
        boot_query = port == QUERY_PORT || item.is_some();
        if boot_query && (ciaddr.is_unspecified() || requested.is_some()) {
            // A boot query needs the address the client already has, a
            // request for an address is none of our business.
            eprintln!("dhcp: ignored a boot query without an address");
            return None;
        }
        if boot_query {
            if let Some(server_id) = selected {
                if server_id != Ipv4Addr::from(server) {
                    // The query is meant for a different server.
                    return None;
                }
            }
        }
        if let Some(value) = item {
            let kind = u16::from_be_bytes([value[0], value[1]]);
            let layer = u16::from_be_bytes([value[2], value[3]]);
            if kind != 0 || layer != 0 {
                eprintln!("dhcp: unsupported boot type {kind} layer {layer}");
                return None;
            }
            boot_item = Some(value);
        }
        if boot_query && boot_file.is_empty() {
            eprintln!("dhcp: no boot file for this architecture");
            return None;
        }
    }
    // Boot discovery is classified before the address assignment: the
    // broadcasts use port 67, the directed boot queries use port 4011.
    if port == QUERY_PORT && !boot_query {
        return None;
    }
    if !full && !boot_query && message != DISCOVER {
        // The client tells which offer it picked. When that is another
        // server, another one on the network answered the discovery
        // first and the boot of the client goes somewhere else.
        if message == REQUEST {
            let ours = Ipv4Addr::from(server);
            if let Some(picked) = selected {
                if picked != ours {
                    eprintln!(
                        "dhcp: the client took the offer of {picked}, not the one of the phone ({ours})"
                    );
                }
            }
        }
        // In proxy mode the router owns the address assignment: the phone
        // only answers the discovery with the boot parameters.
        return None;
    }
    let response_type = if message == REQUEST || message == INFORM {
        ACK
    } else {
        OFFER
    };
    let mut yiaddr = [0u8; 4];
    if full && !boot_query {
        // The phone hands out the addresses itself.
        let mut mac = [0u8; 6];
        mac.copy_from_slice(&request[28..34]);
        match message {
            DISCOVER => {
                let address = match leases.get(&mac) {
                    Some(address) => *address,
                    None => {
                        let address = allocate(&server, leases);
                        leases.insert(mac, address);
                        address
                    }
                };
                yiaddr = address;
            }
            REQUEST => {
                if let Some(address) = leases.get(&mac) {
                    yiaddr = *address;
                } else if !ciaddr.is_unspecified() {
                    yiaddr = ciaddr.octets();
                    leases.insert(mac, yiaddr);
                } else {
                    return None;
                }
            }
            INFORM => {
                if ciaddr.is_unspecified() {
                    return None;
                }
                yiaddr = ciaddr.octets();
            }
            _ => return None,
        }
    }

    let mut reply = vec![0u8; 240];
    reply[0] = 2; // BOOTREPLY
    reply[1] = request[1]; // hardware type
    reply[2] = request[2]; // hardware length
    reply[3] = 0; // hops
    reply[4..8].copy_from_slice(&request[4..8]); // transaction id
    reply[10..16].copy_from_slice(&request[10..16]); // flags and client address
    if boot_item.is_some() {
        // PXE 2.1 boot server answer: report the address the client already
        // has and never grant a lease.
        yiaddr = ciaddr.octets();
        reply[12..16].copy_from_slice(&[0, 0, 0, 0]);
    }
    reply[16..20].copy_from_slice(&yiaddr);
    reply[20..24].copy_from_slice(&server); // next server
    reply[28..44].copy_from_slice(&request[28..44]); // client hardware address
    reply[236..240].copy_from_slice(&COOKIE);
    // The legacy boot file name.
    let name = boot_file.as_bytes();
    let name_len = name.len().min(128);
    reply[108..108 + name_len].copy_from_slice(&name[..name_len]);

    let mut payload: Vec<u8> = Vec::new();
    push_option(&mut payload, 53, &[response_type]);
    push_option(&mut payload, 54, &server); // server identifier
    if let Some(client_id) = options.get(&61) {
        // RFC 6842: the client identifier comes back unchanged.
        push_option(&mut payload, 61, client_id);
    }
    push_option(&mut payload, 66, &server); // tftp server name
    push_option(&mut payload, 67, name); // boot file name
    if full && !boot_query {
        push_option(&mut payload, 1, &[255, 255, 255, 0]); // subnet mask
        push_option(&mut payload, 3, &gateway(job)); // router
        push_option(&mut payload, 6, &gateway(job)); // dns
        push_option(&mut payload, 51, &[0, 0, 14, 16]); // one hour lease
    } else {
        push_option(&mut payload, 60, b"PXEClient");
    }
    if is_pxe {
        for code in [93u8, 94, 97] {
            if let Some(value) = options.get(&code) {
                push_option(&mut payload, code, value);
            }
        }
    }
    if let Some(item) = boot_item {
        // The boot item goes back inside the vendor option: the sub option 71
        // holds exactly the four bytes of the item the client asked for.
        let mut vendor = vec![BOOT_ITEM, 4];
        vendor.extend_from_slice(&item);
        vendor.push(255);
        push_option(&mut payload, 43, &vendor);
    }
    reply.extend_from_slice(&payload);
    reply.push(255);

    eprintln!(
        "dhcp: -> {} mac={} boot={boot_file} yiaddr={} port={port} item={}",
        if response_type == OFFER { "OFFER" } else { "ACK" },
        hex_mac(&request[28..34]),
        dotted(&yiaddr),
        if boot_item.is_some() { "yes" } else { "no" }
    );

    let flags = u16::from_be_bytes([request[10], request[11]]);
    let target = if boot_query && (port == QUERY_PORT || flags & 0x8000 == 0) {
        // A directed discovery is answered on the socket of the client.
        Target::Source(from)
    } else if !boot_query && !ciaddr.is_unspecified() {
        Target::Unicast(ciaddr)
    } else {
        Target::Broadcast
    };
    Some((reply, target))
}

/// Reads the PXE boot item out of the vendor specific option 43.
///
/// The option holds a list of sub options. The boot item is the one with the
/// number 71 and it is always four bytes long: the type and the layer of the
/// boot menu. Returns the item and whether the option was well formed.
fn parse_pxe_boot_item(raw: &[u8]) -> (Option<[u8; 4]>, bool) {
    let mut item: Option<[u8; 4]> = None;
    let mut index = 0usize;
    while index < raw.len() {
        let code = raw[index];
        index += 1;
        if code == 255 {
            return (item, true);
        }
        if code == 0 {
            continue;
        }
        if index >= raw.len() {
            return (None, false);
        }
        let length = raw[index] as usize;
        index += 1;
        if length > raw.len() - index {
            return (None, false);
        }
        if code == BOOT_ITEM {
            if length != 4 || item.is_some() {
                return (None, false);
            }
            let mut value = [0u8; 4];
            value.copy_from_slice(&raw[index..index + 4]);
            item = Some(value);
        }
        index += length;
    }
    (item, true)
}

/// Picks the boot file. A client that already runs iPXE takes the script URL
/// directly, an explicit file wins over the architecture default, a UEFI HTTP
/// boot client needs a full http:// URI and everyone else gets the iPXE
/// loader for its architecture over TFTP.
fn boot_file(options: &HashMap<u8, Vec<u8>>, job: &Job, http_boot: bool) -> String {
    let base = format!("http://{}:{}", job.ip, job.http_port);
    let ipxe_hint = options.contains_key(&175)
        || options
            .get(&77)
            .map(|value| String::from_utf8_lossy(value).to_lowercase().contains("ipxe"))
            .unwrap_or(false);
    if ipxe_hint {
        return format!("{base}/boot.ipxe");
    }
    if !job.boot_file.is_empty() {
        return job.boot_file.clone();
    }
    if http_boot {
        // The HTTPClient vendor class carries its own five digit arch code:
        // 00016 = x86-64, 00019 = aarch64. Parse it out of option 60.
        let http_arch = options
            .get(&60)
            .and_then(|value| std::str::from_utf8(value).ok())
            .and_then(|value| {
                value
                    .split(':')
                    .find(|part| part.len() == 5 && part.chars().all(|c| c.is_ascii_digit()))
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
        Some(7) | Some(9) => "ipxe-x86_64.efi".to_string(),
        Some(11) => "ipxe-arm64.efi".to_string(),
        // No architecture at all: the client is a legacy BIOS ROM.
        None => "undionly.kpxe".to_string(),
        _ => String::new(),
    }
}

/// The gateway of the network: the router that handed out the lease.
fn gateway(job: &Job) -> Vec<u8> {
    match job.upstream {
        Some(address) => address.octets().to_vec(),
        None => parse_ipv4(&job.ip).unwrap_or([0, 0, 0, 0]).to_vec(),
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
    if let Ok(address) = ip.parse::<Ipv4Addr>() {
        let _ = probe.send_to(payload, SocketAddrV4::new(address, port));
    }
    eprintln!("dhcp: self-test probe sent on port {port}");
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

fn hex_mac(raw: &[u8]) -> String {
    raw.iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<Vec<_>>()
        .join(":")
}

fn dotted(raw: &[u8]) -> String {
    raw.iter().map(|byte| byte.to_string()).collect::<Vec<_>>().join(".")
}

/// The options of a packet. A repeated option is put together, the same way
/// the reference implementation reads it.
fn parse_options(raw: &[u8]) -> Option<HashMap<u8, Vec<u8>>> {
    let mut options: HashMap<u8, Vec<u8>> = HashMap::new();
    let mut index = 0usize;
    while index < raw.len() {
        let code = raw[index];
        index += 1;
        if code == 255 {
            return Some(options);
        }
        if code == 0 {
            continue;
        }
        if index >= raw.len() {
            return None;
        }
        let length = raw[index] as usize;
        index += 1;
        if index + length > raw.len() {
            return None;
        }
        options
            .entry(code)
            .or_default()
            .extend_from_slice(&raw[index..index + length]);
        index += length;
    }
    None
}

fn push_option(packet: &mut Vec<u8>, code: u8, value: &[u8]) {
    if value.is_empty() || value.len() > 255 {
        return;
    }
    packet.push(code);
    packet.push(value.len() as u8);
    packet.extend_from_slice(value);
}
