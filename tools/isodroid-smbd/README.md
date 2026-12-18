# SMB server wrapper (paltaio/rust-smb-server)

This is a small Android-targeted binary used by ISOdroid. It reads one job file
argument (shell-like `KEY='value'` lines), starts `smb-server` with `LocalFsBackend`
shares, and deletes the job file.

Job fields:
- `PORT`
- `SMB_USER`
- `SMB_PASS` (empty = guest/public shares)
- `SHARE_COUNT`
- `SHARE_<n>_NAME`, `SHARE_<n>_PATH`, `SHARE_<n>_RO` (`1` = read-only)

The app starts it as root from `app/src/main/jniLibs/<abi>/libisodroid_smbd.so`.
Builds are produced by `.github/workflows/build-smbd.yml` (musl static targets).