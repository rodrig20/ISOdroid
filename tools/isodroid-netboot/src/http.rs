use crate::net::resolve;
use crate::Job;
use std::fs::File;
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{TcpListener, TcpStream};
use std::thread;
use std::time::Duration;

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
        thread::spawn(move || {
            let _ = handle(stream, &shared);
        });
    }
}

fn handle(mut stream: TcpStream, job: &Job) -> io::Result<()> {
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut request_line = String::new();
    if reader.read_line(&mut request_line)? == 0 {
        return Ok(());
    }
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("/").to_string();

    let mut range: Option<(u64, Option<u64>)> = None;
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
            if name.trim().eq_ignore_ascii_case("range") {
                range = parse_range(value.trim());
            }
        }
    }
    if method != "GET" && method != "HEAD" {
        return status(&mut stream, 405, "Method Not Allowed", &[]);
    }

    let path = target.split('?').next().unwrap_or("/");
    let file = match resolve(&job.www_dir, path) {
        Some(file) => file,
        None => {
            eprintln!("http: {method} {path} -> 404 (bad path)");
            return status(&mut stream, 404, "Not Found", &[]);
        }
    };
    let mut file = match File::open(&file) {
        Ok(file) => file,
        Err(_) => {
            eprintln!("http: {method} {path} -> 404 (missing)");
            return status(&mut stream, 404, "Not Found", &[]);
        }
    };
    let size = file.metadata().map(|meta| meta.len()).unwrap_or(0);
    eprintln!("http: {method} {path} -> 200 ({size} bytes)");

    let (start, end) = match range {
        Some((start, end)) => {
            let last = size.saturating_sub(1);
            let end = end.unwrap_or(last).min(last);
            if size == 0 || start > end || start >= size {
                return status(&mut stream, 416, "Range Not Satisfiable", &[]);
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
    header.push_str("Connection: close\r\n\r\n");
    stream.write_all(header.as_bytes())?;
    if method == "HEAD" || length == 0 {
        return Ok(());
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
        stream.write_all(&chunk[..read])?;
        remaining -= read as u64;
    }
    let _ = stream.flush();
    Ok(())
}

fn status(stream: &mut TcpStream, code: u16, reason: &str, extra: &[(&str, String)]) -> io::Result<()> {
    let mut header = format!("HTTP/1.1 {code} {reason}\r\n");
    for (name, value) in extra {
        header.push_str(&format!("{name}: {value}\r\n"));
    }
    header.push_str("Content-Length: 0\r\nConnection: close\r\n\r\n");
    stream.write_all(header.as_bytes())
}

fn parse_range(value: &str) -> Option<(u64, Option<u64>)> {
    let spec = value.strip_prefix("bytes=")?;
    let (start, end) = spec.split_once('-')?;
    if start.is_empty() {
        let suffix: u64 = end.parse().ok()?;
        return Some((0, Some(suffix)));
    }
    let start: u64 = start.parse().ok()?;
    if end.is_empty() {
        return Some((start, None));
    }
    Some((start, Some(end.parse().ok()?)))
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
