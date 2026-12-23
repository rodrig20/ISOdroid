use crate::net::{bind_udp, resolve};
use crate::Job;
use std::fs::File;
use std::io::{self, Read};
use std::net::{SocketAddr, UdpSocket};
use std::time::Duration;

const RRQ: u16 = 1;
const DATA: u16 = 3;
const ACK: u16 = 4;
const ERROR: u16 = 5;
const OACK: u16 = 6;
/// The block size used when the client does not ask for a bigger one.
const BLOCK: usize = 512;
/// The biggest block size the server offers.
const MAX_BLOCK: usize = 1428;
/// The smallest block size a client may ask for.
const MIN_BLOCK: usize = 512;

/// Serves the iPXE loader over TFTP. The transfer runs on its own port, the
/// well known port 69 only takes the read request.
pub fn serve(job: Job) {
    // The transfers are pinned to the same link the request came from.
    let device = if job.iface.is_empty() {
        job.route_iface.clone()
    } else {
        job.iface.clone()
    };
    let socket = match bind_udp(&device, job.tftp_port) {
        Ok(socket) => socket,
        Err(err) => {
            eprintln!("tftp: bind failed: {err}");
            return;
        }
    };
    let mut buffer = [0u8; 1024];
    loop {
        let (len, peer) = match socket.recv_from(&mut buffer) {
            Ok(value) => value,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(err) => {
                eprintln!("tftp: receive failed: {err}");
                return;
            }
        };
        if len < 4 {
            continue;
        }
        let opcode = u16::from_be_bytes([buffer[0], buffer[1]]);
        if opcode != RRQ {
            continue;
        }
        let (name, options) = match read_request(&buffer[2..len]) {
            Some(value) => value,
            None => continue,
        };
        eprintln!("tftp: RRQ {name} from {peer} options=[{}]", describe(&options));
        let path = match resolve(&job.www_dir, &name) {
            Some(path) => path,
            None => {
                eprintln!("tftp: rejected path {name}");
                let _ = send_error(&socket, peer, 1);
                continue;
            }
        };
        let mut file = match File::open(&path) {
            Ok(file) => file,
            Err(_) => {
                eprintln!("tftp: file not found {name}");
                let _ = send_error(&socket, peer, 1);
                continue;
            }
        };
        let size = file.metadata().map(|meta| meta.len()).unwrap_or(0);
        let transfer = match bind_udp(&device, 0) {
            Ok(socket) => socket,
            Err(_) => continue,
        };
        // The client may ask for a bigger block size and for the size of the
        // file. Both are answered in the options acknowledgement.
        let mut block_size = BLOCK;
        let mut accepted: Vec<(String, String)> = Vec::new();
        if let Some(value) = option_value(&options, "blksize") {
            if let Ok(requested) = value.parse::<usize>() {
                if requested >= MIN_BLOCK && requested <= 65464 {
                    block_size = requested.min(MAX_BLOCK);
                    accepted.push(("blksize".to_string(), block_size.to_string()));
                }
            }
        }
        if option_value(&options, "tsize").is_some() {
            // The size of the file is always the real one. The option ROM
            // compares it with the memory it has and refuses the boot file
            // right away when it does not fit ("NBP too big").
            accepted.push(("tsize".to_string(), size.to_string()));
        }
        if !accepted.is_empty() {
            let mut packet = Vec::new();
            packet.extend_from_slice(&OACK.to_be_bytes());
            for (key, value) in &accepted {
                packet.extend_from_slice(key.as_bytes());
                packet.push(0);
                packet.extend_from_slice(value.as_bytes());
                packet.push(0);
            }
            let _ = transfer.send_to(&packet, peer);
            let accepted_text: Vec<String> = accepted
                .iter()
                .map(|(key, value)| format!("{key}={value}"))
                .collect();
            eprintln!("tftp: oack {name} {}", accepted_text.join(" "));
            // The client confirms the options with the acknowledgement of the
            // block zero. A client that only wanted the size of the file
            // stops the transfer with an error instead.
            match wait_for_ack(&transfer, peer, 0) {
                Wait::Error(code) => {
                    eprintln!("tftp: the client stopped the transfer (error {code})");
                    continue;
                }
                Wait::Timeout => {
                    eprintln!("tftp: the client did not confirm the options");
                }
                Wait::Ok => {}
            }
        }
        eprintln!("tftp: sending {name} ({size} bytes)");
        send_file(transfer, file, peer, block_size);
    }
}

/// Sends the file in blocks of the negotiated size.
fn send_file(socket: UdpSocket, mut file: File, peer: SocketAddr, block_size: usize) {
    let mut block: u16 = 1;
    let mut data = vec![0u8; block_size];
    loop {
        let read = match file.read(&mut data) {
            Ok(read) => read,
            Err(_) => return,
        };
        let mut packet = Vec::with_capacity(4 + read);
        packet.extend_from_slice(&DATA.to_be_bytes());
        packet.extend_from_slice(&block.to_be_bytes());
        packet.extend_from_slice(&data[..read]);
        match deliver(&socket, &packet, peer) {
            Deliver::Ok => {}
            Deliver::Error(code) => {
                eprintln!("tftp: the client stopped the transfer (error {code})");
                return;
            }
            Deliver::Failed => {
                eprintln!("tftp: the client did not acknowledge block {block}");
                return;
            }
        }
        if read < block_size {
            return;
        }
        block = block.wrapping_add(1);
    }
}

/// The result of waiting for an acknowledgement.
enum Wait {
    /// The expected acknowledgement arrived.
    Ok,
    /// The client sent an error packet and gave the transfer up.
    Error(u16),
    /// Nothing arrived in time.
    Timeout,
}

/// The result of sending one block.
enum Deliver {
    Ok,
    Error(u16),
    Failed,
}

/// Sends one block and waits for its acknowledgement, retrying a few times.
fn deliver(socket: &UdpSocket, packet: &[u8], peer: SocketAddr) -> Deliver {
    for _ in 0..5 {
        if socket.send_to(packet, peer).is_err() {
            return Deliver::Failed;
        }
        match wait_for_ack(socket, peer, u16::from_be_bytes([packet[2], packet[3]])) {
            Wait::Ok => return Deliver::Ok,
            Wait::Error(code) => return Deliver::Error(code),
            Wait::Timeout => continue,
        }
    }
    Deliver::Failed
}

/// Waits for the acknowledgement of a block. Packets that are not the
/// expected acknowledgement are ignored, an error packet ends the transfer.
fn wait_for_ack(socket: &UdpSocket, peer: SocketAddr, block: u16) -> Wait {
    let _ = socket.set_read_timeout(Some(Duration::from_secs(2)));
    let mut packet = [0u8; 64];
    loop {
        match socket.recv_from(&mut packet) {
            Ok((len, from)) => {
                if len < 4 || from != peer {
                    continue;
                }
                let opcode = u16::from_be_bytes([packet[0], packet[1]]);
                let number = u16::from_be_bytes([packet[2], packet[3]]);
                if opcode == ACK {
                    if number == block {
                        return Wait::Ok;
                    }
                    continue;
                }
                if opcode == ERROR {
                    return Wait::Error(number);
                }
            }
            Err(err)
                if err.kind() == io::ErrorKind::WouldBlock || err.kind() == io::ErrorKind::TimedOut =>
            {
                return Wait::Timeout
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return Wait::Timeout,
        }
    }
}

/// Reads the file name and the options of a read request.
///
/// The transfer mode ("octet") follows the file name, the options come
/// after it. Reading the mode as an option would shift every option by one
/// and the client would get neither the block size nor the size of the file.
fn read_request(raw: &[u8]) -> Option<(String, Vec<(String, String)>)> {
    let end = raw.iter().position(|byte| *byte == 0)?;
    let name = String::from_utf8_lossy(&raw[..end]).to_string();
    let rest = &raw[end + 1..];
    let mode_end = match rest.iter().position(|byte| *byte == 0) {
        Some(position) => position,
        None => return Some((name, Vec::new())),
    };
    let mut options: Vec<(String, String)> = Vec::new();
    let mut parts = rest[mode_end + 1..].split(|byte| *byte == 0);
    loop {
        let key = match parts.next() {
            Some(key) if !key.is_empty() => String::from_utf8_lossy(key).to_lowercase(),
            _ => break,
        };
        let value = match parts.next() {
            Some(value) => String::from_utf8_lossy(value).to_string(),
            None => break,
        };
        options.push((key, value));
    }
    Some((name, options))
}

/// The value of one option.
fn option_value(options: &[(String, String)], key: &str) -> Option<String> {
    options
        .iter()
        .find(|(name, _)| name == key)
        .map(|(_, value)| value.clone())
}

/// The options of a request for the log.
fn describe(options: &[(String, String)]) -> String {
    options
        .iter()
        .map(|(key, value)| format!("{key}={value}"))
        .collect::<Vec<_>>()
        .join(" ")
}

fn send_error(socket: &UdpSocket, peer: SocketAddr, code: u8) -> io::Result<()> {
    let mut packet = Vec::new();
    packet.extend_from_slice(&ERROR.to_be_bytes());
    packet.extend_from_slice(&code.to_be_bytes());
    packet.extend_from_slice(b"file not found\0");
    socket.send_to(&packet, peer).map(|_| ())
}
