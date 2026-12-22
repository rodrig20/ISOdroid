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
    let started = Instant::now();
    loop {
        let _ = stream.set_read_timeout(Some(Duration::from_secs(60)));
        let mut request_line = String::new();
        if reader.read_line(&mut request_line)? == 0 {
            return Ok(());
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
            eprintln!(
                "http: {method} {path} -> 200 ({size} bytes, request {requests}, {:.2} MB/s, {:.1} KiB/req, {:.0} req/s)",
                speed,
                per_request,
                rate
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
        let mut remaining = length;
        let mut chunk = vec![0u8; 64 * 1024];
        while remaining > 0 {
            let want = std::cmp::min(chunk.len() as u64, remaining) as usize;
            let read = file.read(&mut chunk[..want])?;
            if read == 0 {
                break;
            }
            writer.write_all(&chunk[..read])?;
            served += read as u64;
            remaining -= read as u64;
        }
        writer.flush()?;
        if !keep_alive {
            return Ok(());
        }
    }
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
