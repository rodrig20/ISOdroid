use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::net::SocketAddr;
use std::path::PathBuf;

use smb_server::{Access, LocalFsBackend, Share, SmbServer};

fn unquote_shell(v: &str) -> String {
    let v = v.trim();
    if v.len() >= 2 && v.starts_with('\'') && v.ends_with('\'') {
        let inner = &v[1..v.len() - 1];
        return inner.replace("'\"'\"'", "'");
    }
    if v.len() >= 2 && v.starts_with('"') && v.ends_with('"') {
        return v[1..v.len() - 1].to_string();
    }
    v.to_string()
}

fn parse_job(path: &str) -> Result<BTreeMap<String, String>, String> {
    let text = fs::read_to_string(path).map_err(|e| format!("cannot read job file: {e}"))?;
    // Best-effort delete: contains password.
    let _ = fs::remove_file(path);
    let mut map = BTreeMap::new();
    for line in text.lines() {
        let line = line.trim_end_matches('\r');
        let line_trim = line.trim();
        if line_trim.is_empty() || line_trim.starts_with('#') {
            continue;
        }
        if let Some((k, v)) = line.split_once('=') {
            map.insert(k.trim().to_string(), unquote_shell(v));
        }
    }
    Ok(map)
}

fn get(map: &BTreeMap<String, String>, key: &str) -> String {
    map.get(key).cloned().unwrap_or_default()
}

async fn run() -> Result<(), String> {
    let args: Vec<String> = env::args().collect();
    if args.len() != 2 {
        return Err("expected exactly 1 argument: <job-file>".to_string());
    }
    let job_path = &args[1];
    let map = parse_job(job_path)?;

    let port: u16 = get(&map, "PORT").parse().unwrap_or(445);
    let listen: SocketAddr = format!("0.0.0.0:{port}")
        .parse()
        .map_err(|e| format!("invalid listen address: {e}"))?;
    let user = get(&map, "SMB_USER");
    let pass = get(&map, "SMB_PASS");
    let guest = pass.is_empty() || get(&map, "GUEST") == "1";
    let share_count: usize = get(&map, "SHARE_COUNT").parse().unwrap_or(0);
    if share_count == 0 {
        return Err("no shares configured".to_string());
    }

    let mut builder = SmbServer::builder().listen(listen);
    let mut added = 0usize;
    if !guest {
        let uname = if user.is_empty() { "isodroid".to_string() } else { user };
        builder = builder.user(uname.clone(), pass.clone());
        for i in 1..=share_count {
            let name = get(&map, &format!("SHARE_{i}_NAME"));
            let path = get(&map, &format!("SHARE_{i}_PATH"));
            let ro = get(&map, &format!("SHARE_{i}_RO")) == "1";
            if name.is_empty() || path.is_empty() { continue; }
            let backend = LocalFsBackend::new(PathBuf::from(&path))
                .map_err(|e| format!("share '{name}': cannot open path '{path}': {e}"))?;
            let access = if ro { Access::Read } else { Access::ReadWrite };
            builder = builder.share(Share::new(name, backend).user(uname.clone(), access));
            added += 1;
        }
    } else {
        for i in 1..=share_count {
            let name = get(&map, &format!("SHARE_{i}_NAME"));
            let path = get(&map, &format!("SHARE_{i}_PATH"));
            let ro = get(&map, &format!("SHARE_{i}_RO")) == "1";
            if name.is_empty() || path.is_empty() { continue; }
            let backend = LocalFsBackend::new(PathBuf::from(&path))
                .map_err(|e| format!("share '{name}': cannot open path '{path}': {e}"))?;
            let share = if ro {
                Share::new(name, backend).public_read_only()
            } else {
                Share::new(name, backend).public()
            };
            builder = builder.share(share);
            added += 1;
        }
    }

    if added == 0 {
        return Err("no valid shares configured".to_string());
    }

    let server = builder.build().map_err(|e| format!("server config error: {e}"))?;
    eprintln!("isodroid-smbd: listening on 0.0.0.0:{port} shares={added} guest={guest}");
    let _bound = server.bind().await.map_err(|e| format!("bind/listen failed on port {port}: {e}"))?;
    server.serve().await.map_err(|e| format!("server error: {e}"))?;
    Ok(())
}

#[tokio::main]
async fn main() {
    if let Err(e) = run().await {
        eprintln!("Error: {e}");
        std::process::exit(1);
    }
}