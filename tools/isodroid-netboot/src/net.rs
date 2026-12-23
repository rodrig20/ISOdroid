use std::io;
use std::net::UdpSocket;
use std::os::fd::FromRawFd;

/// Binds a UDP socket that only talks on [iface].
///
/// The interface is pinned with SO_BINDTODEVICE so the broadcast replies leave
/// through the Wi-Fi link even when the phone has a cellular default route.
pub fn bind_udp(iface: &str, port: u16) -> io::Result<UdpSocket> {
    let fd = unsafe { libc::socket(libc::AF_INET, libc::SOCK_DGRAM, 0) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    if let Err(err) = configure(fd, iface, port) {
        unsafe { libc::close(fd) };
        return Err(err);
    }
    Ok(unsafe { UdpSocket::from_raw_fd(fd) })
}

fn configure(fd: i32, iface: &str, port: u16) -> io::Result<()> {
    let one: i32 = 1;
    set_option(fd, libc::SOL_SOCKET, libc::SO_REUSEADDR, &one.to_ne_bytes())?;
    set_option(fd, libc::SOL_SOCKET, libc::SO_BROADCAST, &one.to_ne_bytes())?;
    if !iface.is_empty() {
        let mut name = iface.as_bytes().to_vec();
        name.push(0);
        set_option(fd, libc::SOL_SOCKET, libc::SO_BINDTODEVICE, &name)?;
    }
    let mut address: libc::sockaddr_in = unsafe { std::mem::zeroed() };
    address.sin_family = libc::AF_INET as libc::sa_family_t;
    address.sin_port = port.to_be();
    // INADDR_ANY: the broadcast from a booting PC has to reach this socket.
    address.sin_addr.s_addr = 0;
    let bound = unsafe {
        libc::bind(
            fd,
            &address as *const libc::sockaddr_in as *const libc::sockaddr,
            std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
        )
    };
    if bound != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn set_option(fd: i32, level: i32, name: i32, value: &[u8]) -> io::Result<()> {
    let result = unsafe {
        libc::setsockopt(
            fd,
            level,
            name,
            value.as_ptr() as *const libc::c_void,
            value.len() as libc::socklen_t,
        )
    };
    if result != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// Resolves a request path inside [root]. Rejects traversal, absolute paths
/// and NUL bytes; symlinks inside the served folder are allowed on purpose
/// (the image is linked in from app storage).
/// Parses an IPv4 address in dotted notation.
pub fn parse_ipv4(text: &str) -> Option<[u8; 4]> {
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

pub fn resolve(root: &str, request: &str) -> Option<std::path::PathBuf> {
    let decoded = percent_decode(request);
    let trimmed = decoded.trim_start_matches('/');
    if trimmed.is_empty() {
        return None;
    }
    let mut path = std::path::PathBuf::from(root);
    for part in trimmed.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." || part.contains('\0') {
            return None;
        }
        path.push(part);
    }
    Some(path)
}

fn percent_decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut index = 0;
    while index < bytes.len() {
        if bytes[index] == b'%' && index + 2 < bytes.len() {
            let high = (bytes[index + 1] as char).to_digit(16);
            let low = (bytes[index + 2] as char).to_digit(16);
            if let (Some(high), Some(low)) = (high, low) {
                out.push((high * 16 + low) as u8);
                index += 3;
                continue;
            }
        }
        out.push(bytes[index]);
        index += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}
