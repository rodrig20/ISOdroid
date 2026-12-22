use crate::net::bind_udp;
use crate::Job;
use std::collections::HashMap;
use std::io;
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::thread;

const COOKIE: [u8; 4] = [0x63, 0x82, 0x53, 0x63];
const DISCOVER: u8 = 1;
const OFFER: u8 = 2;
const REQUEST: u8 = 3;
const ACK: u8 = 5;
const INFORM: u8 = 8;
/// PXE 2.1 directed boot queries arrive on their own port.
const QUERY_PORT: u16 = 4011;

/// Serves the PXE boot options in proxy mode: the phone never hands out an
/// address, the router keeps that job. Only the boot file options are added,
/// so a booting PC gets the iPXE loader from this phone.
pub fn serve(job: Job) {
    let socket = match bind_udp(&job.iface, job.dhcp_port) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("dhcp: bind failed: {err}");
            return;
        }
    };
    if let Ok(query) = bind_udp(&job.iface, QUERY_PORT) {
        let shared = job.clone();
        thread::spawn(move || query_loop(query, shared));
    }
    // Prove the UDP receive path works without waiting for a PC: one short
    // non-DHCP datagram to our own port, which Linux loops back to local
    // listeners. If "dhcp: udp ... on 67" never shows up in the log, the
    // daemon (or the binary) is not the one running.
    self_test(&job.iface, job.dhcp_port, &job.ip);
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    loop {
        let (len, _) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => {
                eprintln!("dhcp: receive failed: {err}");
                return;
            }
        };
        // Log at the UDP layer too, before any DHCP parsing: if this line is
        // missing the phone never received the broadcast at all.
        eprintln!("dhcp: udp {len} bytes on {}", job.dhcp_port);
        if let Some(reply) = build_reply(&buffer[..len], &job, false, &mut leases) {
            let _ = socket.send_to(&reply, target(&buffer[..len]));
        }
    }
}

fn query_loop(socket: UdpSocket, job: Job) {
    self_test(&job.iface, QUERY_PORT, &job.ip);
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    loop {
        let (len, _) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return,
        };
        eprintln!("dhcp: udp {len} bytes on {QUERY_PORT}");
        if let Some(reply) = build_reply(&buffer[..len], &job, true, &mut leases) {
            let _ = socket.send_to(&reply, target(&buffer[..len]));
        }
    }
}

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

    // Log every packet that reaches us. This is the single most useful line
    // for diagnosing "the PC does nothing": if it never appears, the phone and
    // the PC are not in the same L2 broadcast domain (VLAN / AP isolation /
    // DHCP snooping on a corporate switch).
    let class = options
        .get(&60)
        .map(|v| String::from_utf8_lossy(v).to_string())
        .unwrap_or_default();
    let arch = options
        .get(&93)
        .filter(|v| v.len() >= 2)
        .map(|v| u16::from_be_bytes([v[0], v[1]]));
    eprintln!(
        "dhcp: recv {} mac={} arch={:?} class={}{}",
        message_name(message),
        hex_mac(&request[28..34]),
        arch,
        class,
        if directed { " [4011]" } else { "" }
    );

    // A renewal belongs to the router that owns the lease.
    if configured && message != INFORM && !full {
        eprintln!("dhcp: ignored renewal (ciaddr={})", dotted(ciaddr));
        return None;
    }
    // Only PXE / HTTP-boot clients get boot options, everyone else uses the router.
    let upper = class.to_uppercase();
    let is_pxe = upper.contains("PXECLIENT") || options.contains_key(&93);
    // UEFI HTTP Boot (the "UEFI: HTTP IPv4" firmware entry) uses an
    // "HTTPClient:Arch:..." vendor class and expects an http:// URI, not TFTP.
    let is_http = upper.contains("HTTPCLIENT");
    if !is_pxe && !is_http && !full {
        eprintln!("dhcp: ignored non-PXE client");
        return None;
    }
    // Never answer the phone's own DHCP client.
    if let Some(mac) = job.mac {
        if request[28..34] == mac {
            eprintln!("dhcp: ignored own request");
            return None;
        }
    }
    let boot_item = options.get(&43).cloned();
    let boot_query = directed || boot_item.is_some();
    if message == REQUEST && !boot_query && !full {
        // The real server confirms the lease; the boot options sent with the
        // offer are what the client boots from.
        eprintln!("dhcp: ignored plain REQUEST (router owns the lease)");
        return None;
    }
    let server = parse_ipv4(&job.ip)?;
    // Full DHCP: allocate an address in the server's /24 for this MAC.
    let assigned = if full {
        let mut mac = [0u8; 6];
        mac.copy_from_slice(&request[28..34]);
        let ip = if let Some(existing) = leases.get(&mac) {
            *existing
        } else {
            let candidate = allocate(&server, leases);
            leases.insert(mac, candidate);
            candidate
        };
        Some(ip)
    } else {
        None
    };
    let boot_file = boot_file(&options, job, is_http);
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
        // PXE 2.1: the boot item is echoed back inside the vendor option.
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

/// The reply goes to the client when it already has an address, otherwise it
/// is broadcast: the ARP entry of a booting PC does not exist yet.
/// Sends one short non-DHCP datagram to our own listening port at startup.
/// The payload is deliberately too short to parse as DHCP, so the receive
/// loop logs it and drops it without sending a fake OFFER onto the network.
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
}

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
        REQUEST => "REQUEST",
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

fn parse_options(raw: &[u8]) -> HashMap<u8, Vec<u8>> {
    let mut options: HashMap<u8, Vec<u8>> = HashMap::new();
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
        options
            .entry(code)
            .or_default()
            .extend_from_slice(&raw[index..index + len]);
        index += len;
    }
    options
}

fn push_option(packet: &mut Vec<u8>, code: u8, value: &[u8]) {
    if value.is_empty() || value.len() > 255 {
        return;
    }
    packet.push(code);
    packet.push(value.len() as u8);
    packet.extend_from_slice(value);
}

fn parse_ipv4(text: &str) -> Option<[u8; 4]> {
    let mut out = [0u8; 4];
    let parts: Vec<&str> = text.trim().split('.').collect();
    if parts.len() != 4 {
        return None;
    }
    for (index, part) in parts.iter().enumerate() {
        out[index] = part.parse::<u8>().ok()?;
    }
    Some(out)
}
