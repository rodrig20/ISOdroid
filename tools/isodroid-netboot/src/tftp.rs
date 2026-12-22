use crate::net::{bind_udp, resolve};
use crate::Job;
use std::fs::File;
use std::io::{self, Read};
use std::net::{SocketAddr, UdpSocket};
use std::time::Duration;

const BLOCK: usize = 512;
const RRQ: u16 = 1;
const DATA: u16 = 3;
const ACK: u16 = 4;
const ERROR: u16 = 5;

/// Serves the iPXE loader over TFTP. The transfer runs on its own port, the
/// well known port 69 only takes the read request.
pub fn serve(job: Job) {
    let socket = match bind_udp(&job.iface, job.tftp_port) {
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
        let name = match read_name(&buffer[2..len]) {
            Some(name) => name,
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
        let file = match File::open(&path) {
            Ok(file) => file,
            Err(_) => {
                eprintln!("tftp: file not found {name}");
                let _ = send_error(&socket, peer, 1);
                continue;
            }
        };
        let transfer = match bind_udp(&job.iface, 0) {
            Ok(socket) => socket,
            Err(_) => continue,
        };
        let size = file.metadata().map(|m| m.len()).unwrap_or(0);
        eprintln!("tftp: sending {name} ({size} bytes)");
        send_file(transfer, file, peer);
    }
}

fn send_file(socket: UdpSocket, mut file: File, peer: SocketAddr) {
    let mut block: u16 = 1;
    let mut data = vec![0u8; BLOCK];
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
            return;
        }
        if read < BLOCK {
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
        let _ = socket.set_read_timeout(Some(Duration::from_secs(2)));
        let mut ack = [0u8; 4];
        match socket.recv_from(&mut ack) {
            Ok((len, from)) => {
                if len >= 4 && from == peer {
                    let opcode = u16::from_be_bytes([ack[0], ack[1]]);
                    let number = u16::from_be_bytes([ack[2], ack[3]]);
                    if opcode == ACK && number == u16::from_be_bytes([packet[2], packet[3]]) {
                        return true;
                    }
                }
            }
            Err(_) => {}
        }
    }
    false
}

fn read_name(raw: &[u8]) -> Option<String> {
    let end = raw.iter().position(|byte| *byte == 0)?;
    Some(String::from_utf8_lossy(&raw[..end]).to_string())
}

fn send_error(socket: &UdpSocket, peer: SocketAddr, code: u8) -> io::Result<()> {
    let mut packet = Vec::new();
    packet.extend_from_slice(&ERROR.to_be_bytes());
    packet.extend_from_slice(&code.to_be_bytes());
    packet.extend_from_slice(b"file not found\0");
    socket.send_to(&packet, peer).map(|_| ())
}
