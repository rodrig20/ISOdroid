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
        if let Some(reply) = build_reply(&buffer[..len], &job, false, &mut leases) {
            let _ = socket.send_to(&reply, target(&buffer[..len]));
        }
    }
}

fn query_loop(socket: UdpSocket, job: Job) {
    let mut buffer = [0u8; 1500];
    let mut leases: HashMap<[u8; 6], [u8; 4]> = HashMap::new();
    loop {
        let (len, _) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return,
        };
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
    // A renewal belongs to the router that owns the lease.
    let full = job.dhcp_mode == "full";
    if configured && message != INFORM && !full {
        return None;
    }
    // Only PXE clients get boot options, everyone else uses the router.
    let is_pxe = options
        .get(&60)
        .map(|value| String::from_utf8_lossy(value).to_uppercase().contains("PXECLIENT"))
        .unwrap_or(false)
        || options.contains_key(&93);
    if !is_pxe && !full {
        return None;
    }
    // Never answer the phone's own DHCP client.
    if let Some(mac) = job.mac {
        if request[28..34] == mac {
            return None;
        }
    }
    let boot_item = options.get(&43).cloned();
    let boot_query = directed || boot_item.is_some();
    if message == REQUEST && !boot_query && !full {
        // The real server confirms the lease; the boot options sent with the
        // offer are what the client boots from.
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
    let boot_file = boot_file(&options, job);
    let reply_type = if message == DISCOVER { OFFER } else { ACK };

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
    push_option(&mut payload, 66, &server); // tftp server name
    push_option(&mut payload, 67, name); // boot file name
    push_option(&mut payload, 60, b"PXEClient");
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
/// directly, everyone else gets the iPXE loader for its architecture.
fn boot_file(options: &HashMap<u8, Vec<u8>>, job: &Job) -> String {
    if !job.boot_file.is_empty() {
        return job.boot_file.clone();
    }
    let ipxe_hint = options.contains_key(&175)
        || options
            .get(&77)
            .map(|value| String::from_utf8_lossy(value).to_lowercase().contains("ipxe"))
            .unwrap_or(false);
    if ipxe_hint {
        return format!("http://{}:{}/boot.ipxe", job.ip, job.http_port);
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
fn target(request: &[u8]) -> SocketAddrV4 {
    let ciaddr = &request[12..16];
    if ciaddr != [0, 0, 0, 0] {
        return SocketAddrV4::new(Ipv4Addr::new(ciaddr[0], ciaddr[1], ciaddr[2], ciaddr[3]), 68);
    }
    SocketAddrV4::new(Ipv4Addr::BROADCAST, 68)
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
