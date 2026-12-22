use crate::net::resolve;
use crate::Job;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{TcpListener, TcpStream};
use std::os::unix::io::AsRawFd;
use std::thread;
use std::time::{Duration, Instant};

/// The size of the socket buffers. The client asks for the disk in small
/// pieces, so a small buffer makes the transfer crawl.
const SOCKET_BUFFER: i32 = 512 * 1024;

/// Level of the socket options that belong to TCP.
const SOL_TCP: libc::c_int = 1;
/// The option that asks the kernel for the state of the connection.
const TCP_INFO: libc::c_int = 11;

/// Serves the boot script and the image over HTTP. Range requests are
/// supported, iPXE downloads a multi gigabyte image in parts.
pub fn serve(job: Job) {
    let listener = match TcpListener::bind(("0.0.0.0", job.http_port)) {
        Ok(listener) => listener,
        Err(err) => {
            eprintln!("http: bind failed: {err}");
            return;
        }
    };
    for stream in listener.incoming() {
        let stream = match stream {
            Ok(stream) => stream,
            Err(_) => continue,
        };
        let shared = job.clone();
        let spawned = thread::Builder::new()
            .stack_size(256 * 1024)
            .spawn(move || {
                let _ = handle(stream, &shared);
            });
        if spawned.is_err() {
            eprintln!("http: cannot start a thread for the client");
        }
    }
}

/// Handles the requests of one client.
///
/// The connection stays open: iPXE asks for the disk in many small pieces
/// and a new handshake for every one of them costs more time than the
/// answer itself.
fn handle(stream: TcpStream, job: &Job) -> io::Result<()> {
    // A small answer must not wait for the previous one to be confirmed,
    // that is what Nagle would do.
    let _ = stream.set_nodelay(true);
    tune_socket(&stream);
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut writer = stream.try_clone()?;
    let mut requests: u64 = 0;
    let mut served: u64 = 0;
    // Where the time of a transfer goes. The phone needs a moment to
    // answer a request, the rest is the time the client needed to come
    // up with the next one. The second part belongs to the BIOS of the
    // booting computer, it is the only part we cannot change.
    let mut service = Duration::ZERO;
    let mut idle = Duration::ZERO;
    let mut idle_max = Duration::ZERO;
    let mut last_size: u64 = 0;
    let mut last_flush: Option<Instant> = None;
    // The boot image of an ISO does not change while the connection is
    // up, it is read once and kept.
    let mut iso_cache: Option<(String, Option<(Vec<u8>, u32)>)> = None;
    let started = Instant::now();
    // One buffer for the whole connection. It was allocated again for
    // every request, that is 64 kilobytes of fresh memory per block of
    // the image.
    let mut chunk = vec![0u8; 64 * 1024];
    loop {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
        let mut request_line = String::new();
        if reader.read_line(&mut request_line)? == 0 {
            return Ok(());
        }
        // The request has arrived: the time since the last answer is the
        // time the client needed to think about the next block.
        let arrival = Instant::now();
        if let Some(previous) = last_flush {
            let gap = arrival - previous;
            idle += gap;
            if gap > idle_max {
                idle_max = gap;
            }
        }
        if request_line.trim().is_empty() {
            continue;
        }
        let mut parts = request_line.split_whitespace();
        let method = parts.next().unwrap_or("").to_string();
        let target = parts.next().unwrap_or("/").to_string();
        let version = parts.next().unwrap_or("HTTP/1.0").to_string();
        let mut range: Option<(u64, Option<u64>)> = None;
        let mut close = !version.eq_ignore_ascii_case("HTTP/1.1");
        loop {
            let mut line = String::new();
            if reader.read_line(&mut line)? == 0 {
                break;
            }
            let trimmed = line.trim_end();
            if trimmed.is_empty() {
                break;
            }
            if let Some((name, value)) = trimmed.split_once(':') {
                let name = name.trim();
                let value = value.trim();
                if name.eq_ignore_ascii_case("range") {
                    range = parse_range(value);
                } else if name.eq_ignore_ascii_case("connection") {
                    if value.eq_ignore_ascii_case("close") {
                        close = true;
                    } else if value.eq_ignore_ascii_case("keep-alive") {
                        close = false;
                    }
                }
            }
        }
        let keep_alive = !close;
        // From here on the phone works for the client.
        let service_start = Instant::now();
        if method != "GET" && method != "HEAD" {
            status(&mut writer, 405, "Method Not Allowed", keep_alive)?;
            if !keep_alive {
                return Ok(());
            }
            continue;
        }
        let path = target.split('?').next().unwrap_or("/");
        let file = match resolve(&job.www_dir, path) {
            Some(file) => file,
            None => {
                eprintln!("http: {method} {path} -> 404 (bad path)");
                status(&mut writer, 404, "Not Found", keep_alive)?;
                if !keep_alive {
                    return Ok(());
                }
                continue;
            }
        };
        let mut file = match File::open(&file) {
            Ok(file) => file,
            Err(_) => {
                eprintln!("http: {method} {path} -> 404 (missing)");
                status(&mut writer, 404, "Not Found", keep_alive)?;
                if !keep_alive {
                    return Ok(());
                }
                continue;
            }
        };
        let size = file.metadata().map(|meta| meta.len()).unwrap_or(0);
        // An ISO has no boot sector of its own: the first sectors of the
        // file are empty and a BIOS finds nothing to boot from. The boot
        // image of the El Torito record is copied over that empty start,
        // that is what turns the ISO into something a BIOS can boot.
        let patch = if path.to_ascii_lowercase().ends_with(".iso") {
            let found = match &iso_cache {
                Some((cached, image)) if cached == path => image.clone(),
                _ => {
                    let image = iso_boot_image(&mut file);
                    match &image {
                        Some((bytes, start)) => eprintln!(
                            "http: {path}: the El Torito boot image ({} bytes at lba {start}) is served as the boot sector",
                            bytes.len()
                        ),
                        None => eprintln!("http: {path}: no El Torito boot image in this file"),
                    }
                    iso_cache = Some((path.to_string(), image.clone()));
                    image
                }
            };
            found.map(|(bytes, _start)| bytes)
        } else {
            None
        };
        // The BIOS reads the disk in small pieces, that is thousands of
        // requests for one file. Only the first one and then every thousand
        // are written to the log, it would fill the phone otherwise.
        requests += 1;
        if requests == 1 || requests % 1000 == 0 {
            // The speed of the server tells whether the network or the
            // server is the slow part.
            let seconds = started.elapsed().as_secs_f64();
            let speed = if seconds > 0.0 {
                (served as f64 / 1024.0 / 1024.0) / seconds
            } else {
                0.0
            };
            // The average size of a request and the number of requests per
            // second show whether the client pulls the image in many small
            // pieces: that is a latency problem, not a bandwidth problem.
            let per_request = (served as f64 / requests as f64) / 1024.0;
            let rate = requests as f64 / seconds.max(0.001);
            // The split of the time: the work of the phone and the wait
            // for the client. A large wait means the BIOS of the booting
            // computer is the slow part.
            let service_ms = (service.as_secs_f64() * 1000.0) / requests as f64;
            let idle_ms = (idle.as_secs_f64() * 1000.0) / requests as f64;
            // The round trip time the kernel of the phone measured and
            // the congestion window it may fill. A window that stays
            // small means the client takes the image in small bites, a
            // large round trip means the network is the slow part.
            let (round_trip, window, note) = match tcp_stats(&stream) {
                Ok((round_trip, window, segment)) => (
                    format!("{:.2} ms", round_trip as f64 / 1000.0),
                    format!("{} KiB", (window as u64 * segment as u64) / 1024),
                    String::new(),
                ),
                Err(code) => (
                    "?".to_string(),
                    "?".to_string(),
                    format!(" (tcp errno {code})"),
                ),
            };
            eprintln!(
                "http: {method} {path} -> 200 ({size} bytes, request {requests}, {:.2} MB/s, {:.1} KiB/req, {:.0} req/s, svc {service_ms:.2} ms, idle {idle_ms:.2} ms, idle max {:.1} ms, sz {last_size} B, rtt {round_trip}, cwnd {window}{note})",
                speed,
                per_request,
                rate,
                idle_max.as_secs_f64() * 1000.0
            );
        }
        let (start, end) = match range {
            Some((start, end)) => {
                let last = size.saturating_sub(1);
                let end = end.unwrap_or(last).min(last);
                if size == 0 || start > end || start >= size {
                    status(&mut writer, 416, "Range Not Satisfiable", keep_alive)?;
                    if !keep_alive {
                        return Ok(());
                    }
                    continue;
                }
                (start, end)
            }
            None => (0, size.saturating_sub(1)),
        };
        let length = if size == 0 { 0 } else { end - start + 1 };
        last_size = length;
        let mut header = String::new();
        if range.is_some() {
            header.push_str("HTTP/1.1 206 Partial Content\r\n");
            header.push_str(&format!("Content-Range: bytes {start}-{end}/{size}\r\n"));
        } else {
            header.push_str("HTTP/1.1 200 OK\r\n");
        }
        header.push_str(&format!("Content-Type: {}\r\n", content_type(path)));
        header.push_str(&format!("Content-Length: {length}\r\n"));
        header.push_str("Accept-Ranges: bytes\r\n");
        header.push_str("Cache-Control: no-store\r\n");
        header.push_str(if keep_alive {
            "Connection: keep-alive\r\n\r\n"
        } else {
            "Connection: close\r\n\r\n"
        });
        writer.write_all(header.as_bytes())?;
        if method == "HEAD" || length == 0 {
            writer.flush()?;
            if !keep_alive {
                return Ok(());
            }
            continue;
        }
        file.seek(SeekFrom::Start(start))?;
        let mut position = start;
        let mut remaining = length;
        while remaining > 0 {
            // The boot image replaces the first bytes of the file.
            if let Some(image) = &patch {
                if position < image.len() as u64 {
                    let take = std::cmp::min(image.len() as u64 - position, remaining) as usize;
                    writer.write_all(&image[position as usize..position as usize + take])?;
                    position += take as u64;
                    remaining -= take as u64;
                    continue;
                }
            }
            let want = std::cmp::min(chunk.len() as u64, remaining) as usize;
            let read = file.read(&mut chunk[..want])?;
            if read == 0 {
                break;
            }
            writer.write_all(&chunk[..read])?;
            served += read as u64;
            position += read as u64;
            remaining -= read as u64;
        }
        writer.flush()?;
        let flush = Instant::now();
        service += flush - service_start;
        last_flush = Some(flush);
        if !keep_alive {
            return Ok(());
        }
    }
}

/// Reads what the kernel knows about the connection.
///
/// Two numbers matter here. The round trip time is measured by the
/// kernel of the phone, so it says how long a packet really needs to
/// reach the client and come back. The congestion window says how much
/// the phone is allowed to have in flight, counted in segments.
///
/// The fields of the structure have had the same place in the header
/// of the kernel for many years, the first ones are bytes and the rest
/// are words of four bytes. The numbers are written to the log as they
/// are: a kernel with a different layout would only produce nonsense,
/// and that has to be visible instead of being hidden.
fn tcp_stats(stream: &TcpStream) -> Result<(u32, u32, u32), i32> {
    let mut buffer = [0u8; 256];
    let mut length = buffer.len() as libc::socklen_t;
    let result = unsafe {
        libc::getsockopt(
            stream.as_raw_fd(),
            SOL_TCP,
            TCP_INFO,
            buffer.as_mut_ptr() as *mut libc::c_void,
            &mut length,
        )
    };
    if result != 0 {
        return Err(io::Error::last_os_error().raw_os_error().unwrap_or(0));
    }
    let word = |offset: usize| -> u32 {
        u32::from_ne_bytes([
            buffer[offset],
            buffer[offset + 1],
            buffer[offset + 2],
            buffer[offset + 3],
        ])
    };
    // The round trip time in microseconds, the congestion window of the
    // sender in segments and the size of a segment in bytes.
    Ok((word(68), word(80), word(16)))
}

/// The place of the primary volume descriptor of an ISO 9660 image.
const ISO_VOLUME_OFFSET: u64 = 32768;
/// The size of a sector of an ISO 9660 image.
const ISO_SECTOR: u64 = 2048;

/// Reads the boot image of an ISO 9660 image.
///
/// A plain ISO has no boot sector: the first sectors of the file are
/// empty and a BIOS finds nothing to boot from, the screen stays
/// black. The boot image of the El Torito record lives somewhere in
/// the middle of the file. Copying it over the empty start of the file
/// turns the ISO into a disk image that a BIOS can boot: the loader
/// inside it reads the ISO 9660 tree from the same disk afterwards.
///
/// Every step that can fail gives None, a file that is not an ISO is
/// served the way it is.
fn iso_boot_image(file: &mut File) -> Option<(Vec<u8>, u32)> {
    // A file that has a boot sector of its own is left alone.
    if iso_has_boot_sector(file) {
        return None;
    }
    // The primary volume descriptor of the image.
    let mut volume = vec![0u8; ISO_SECTOR as usize];
    file.seek(SeekFrom::Start(ISO_VOLUME_OFFSET)).ok()?;
    file.read_exact(&mut volume).ok()?;
    if &volume[1..6] != b"CD001" {
        return None;
    }
    // The boot record follows it and points to the boot catalog.
    let mut record = vec![0u8; ISO_SECTOR as usize];
    file.seek(SeekFrom::Start(ISO_VOLUME_OFFSET + ISO_SECTOR)).ok()?;
    file.read_exact(&mut record).ok()?;
    if &record[1..6] != b"CD001" {
        return None;
    }
    // The place of the pointer to the catalog is not the same in every
    // tool that writes one, so the few candidates are tried and the one
    // that leads to a catalog with a boot entry in it is kept.
    for offset in 64..80 {
        let lba = u32::from_le_bytes([
            record[offset],
            record[offset + 1],
            record[offset + 2],
            record[offset + 3],
        ]);
        if lba == 0 || lba > 1_000_000 {
            continue;
        }
        let mut catalog = vec![0u8; ISO_SECTOR as usize];
        file.seek(SeekFrom::Start(u64::from(lba) * ISO_SECTOR)).ok()?;
        if file.read_exact(&mut catalog).is_err() {
            continue;
        }
        let entry = match boot_entry(&catalog) {
            Some(entry) => entry,
            None => continue,
        };
        // The image itself. Its length is counted in blocks of 512
        // bytes, its place in the file is counted in sectors of 2048.
        let blocks = u16::from_le_bytes([entry[6], entry[7]]) as usize;
        let start = u32::from_le_bytes([entry[8], entry[9], entry[10], entry[11]]);
        let len = std::cmp::min(blocks * 512, 64 * 1024).max(512);
        let mut image = vec![0u8; len];
        file.seek(SeekFrom::Start(u64::from(start) * ISO_SECTOR)).ok()?;
        file.read_exact(&mut image).ok()?;
        return Some((image, start));
    }
    None
}

/// Tells whether the file starts with a boot sector of its own.
///
/// A disk image has one and a BIOS finds it right away. A plain ISO
/// does not: the first sectors of the file are empty.
fn iso_has_boot_sector(file: &mut File) -> bool {
    let mut sector = [0u8; 512];
    if file.seek(SeekFrom::Start(0)).is_err() {
        return false;
    }
    if file.read_exact(&mut sector).is_err() {
        return false;
    }
    sector[510] == 0x55 && sector[511] == 0xaa
}

/// Finds the boot entry of an El Torito boot catalog.
///
/// The first entry of the catalog is the one a BIOS uses, the entries
/// behind a section header belong to other platforms.
fn boot_entry(catalog: &[u8]) -> Option<&[u8]> {
    if catalog.len() >= 48 && catalog[32] == 0x88 {
        return Some(&catalog[32..48]);
    }
    for i in 0..catalog.len().saturating_sub(16) {
        if catalog[i] == 0x88 && catalog[i + 1] <= 4 {
            return Some(&catalog[i..i + 16]);
        }
    }
    None
}

/// Gives the socket bigger buffers, the client sends its request in pieces.
fn tune_socket(stream: &TcpStream) {
    let size = SOCKET_BUFFER.to_ne_bytes();
    let fd = stream.as_raw_fd();
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_RCVBUF,
            size.as_ptr() as *const libc::c_void,
            size.len() as libc::socklen_t,
        );
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_SNDBUF,
            size.as_ptr() as *const libc::c_void,
            size.len() as libc::socklen_t,
        );
    }
}

fn status(writer: &mut TcpStream, code: u16, reason: &str, keep_alive: bool) -> io::Result<()> {
    let mut header = format!("HTTP/1.1 {code} {reason}\r\n");
    header.push_str("Content-Length: 0\r\n");
    header.push_str(if keep_alive {
        "Connection: keep-alive\r\n\r\n"
    } else {
        "Connection: close\r\n\r\n"
    });
    writer.write_all(header.as_bytes())?;
    writer.flush()
}

fn parse_range(value: &str) -> Option<(u64, Option<u64>)> {
    let spec = value.strip_prefix("bytes=")?;
    let (start, end) = spec.split_once('-')?;
    if start.is_empty() {
        // A suffix range asks for the last bytes of the file.
        let suffix: u64 = end.parse().ok()?;
        return Some((0, Some(suffix)));
    }
    let start: u64 = start.parse().ok()?;
    if end.is_empty() {
        return Some((start, None));
    }
    Some((start, end.parse().ok()))
}

fn content_type(path: &str) -> &'static str {
    let lower = path.to_ascii_lowercase();
    if lower.ends_with(".ipxe") {
        "text/plain; charset=utf-8"
    } else if lower.ends_with(".txt") {
        "text/plain; charset=utf-8"
    } else if lower.ends_with(".html") {
        "text/html; charset=utf-8"
    } else {
        "application/octet-stream"
    }
}
