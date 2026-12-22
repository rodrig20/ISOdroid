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
        eprintln!("tftp: RRQ {name} from {peer}");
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
        // The client may ask for a bigger block size and for the file size.
        let mut block_size = BLOCK;
        if let Some(value) = options
            .iter()
            .find(|(key, _)| key == "blksize")
            .and_then(|(_, value)| value.parse::<usize>().ok())
        {
            if value >= 8 {
                block_size = value.min(MAX_BLOCK);
            }
        }
        let tsize = options
            .iter()
            .find(|(key, _)| key == "tsize")
            .map(|(_, value)| value.to_string());
        // A tsize of zero is only a request for the size of the file.
        let size_only = tsize.as_deref() == Some("0");
        if block_size != BLOCK || tsize.is_some() {
            let mut packet = Vec::new();
            packet.extend_from_slice(&OACK.to_be_bytes());
            packet.extend_from_slice(&0u16.to_be_bytes());
            if block_size != BLOCK {
                packet.extend_from_slice(b"blksize\0");
                packet.extend_from_slice(block_size.to_string().as_bytes());
                packet.push(0);
            }
            if tsize.is_some() {
                packet.extend_from_slice(b"tsize\0");
                packet.extend_from_slice(size.to_string().as_bytes());
                packet.push(0);
            }
            let _ = transfer.send_to(&packet, peer);
            eprintln!("tftp: options {name} blksize={block_size} tsize={size}");
            if size_only {
                // The client only wanted to know how big the file is.
                continue;
            }
            // The client confirms the options with an acknowledgement of the
            // block zero. Some clients skip that, so a timeout is not fatal.
            wait_for_ack(&transfer, peer, 0);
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
        if !deliver(&socket, &packet, peer) {
            eprintln!("tftp: the client did not acknowledge block {block}");
            return;
        }
        if read < block_size {
            return;
        }
        block = block.wrapping_add(1);
    }
}

/// Sends one block and waits for its acknowledgement, retrying a few times.
fn deliver(socket: &UdpSocket, packet: &[u8], peer: SocketAddr) -> bool {
    for _ in 0..5 {
        if socket.send_to(packet, peer).is_err() {
            return false;
        }
        if wait_for_ack(socket, peer, u16::from_be_bytes([packet[2], packet[3]])) {
            return true;
        }
    }
    false
}

/// Waits for the acknowledgement of a block. Packets that are not the
/// expected acknowledgement are ignored.
fn wait_for_ack(socket: &UdpSocket, peer: SocketAddr, block: u16) -> bool {
    let _ = socket.set_read_timeout(Some(Duration::from_secs(2)));
    let mut ack = [0u8; 4];
    loop {
        match socket.recv_from(&mut ack) {
            Ok((len, from)) => {
                if len >= 4 && from == peer {
                    let opcode = u16::from_be_bytes([ack[0], ack[1]]);
                    let number = u16::from_be_bytes([ack[2], ack[3]]);
                    if opcode == ACK && number == block {
                        return true;
                    }
                }
            }
            Err(err)
                if err.kind() == io::ErrorKind::WouldBlock || err.kind() == io::ErrorKind::TimedOut =>
            {
                return false
            }
            Err(err) if err.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return false,
        }
    }
}

/// Reads the file name and the options of a read request.
fn read_request(raw: &[u8]) -> Option<(String, Vec<(String, String)>)> {
    let end = raw.iter().position(|byte| *byte == 0)?;
    let name = String::from_utf8_lossy(&raw[..end]).to_string();
    let mut options: Vec<(String, String)> = Vec::new();
    let mut parts = raw[end + 1..].split(|byte| *byte == 0);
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

fn send_error(socket: &UdpSocket, peer: SocketAddr, code: u8) -> io::Result<()> {
    let mut packet = Vec::new();
    packet.extend_from_slice(&ERROR.to_be_bytes());
    packet.extend_from_slice(&code.to_be_bytes());
    packet.extend_from_slice(b"file not found\0");
    socket.send_to(&packet, peer).map(|_| ())
}
