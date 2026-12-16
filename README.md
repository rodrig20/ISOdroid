# ISOdroid

ISOdroid is an Android app that turns your device into a bootable USB drive. With root access, it can mount disk image files (like `.iso`) and present them to a computer as a USB storage device, just like a flash drive.

> [!IMPORTANT]
> **Status:** This application is currently in its **testing phase**. You might encounter bugs or unexpected behavior depending on your kernel configuration. If you find any issues, please feel free to [open an issue](https://github.com/rodrig20/ISOdroid/issues) with your device logs and kernel version.

## Features

- **Mount Disk Images**: Pick any disk image on your device and mount it as a virtual USB drive.
- **USB Gadget Control**: Turn the USB gadget functionality on or off directly from the app.
- **Modern Interface**: Built with Jetpack Compose and Material 3 for a clean, modern user experience.
- **Manage Images**: Easily add or remove disk images from your mount list.
- **Power Management**: Optionally disable device charging to save battery when connected to a laptop.
- **Multiple Devices (LUNs)**: Supports multiple simulated storage devices. The maximum number of LUNs is set by the `FSG_MAX_LUNS` kernel macro.
- **SMB**: Suppoprts folder/image sharing on the network via SMB.

## Requirements

- **Device & Kernel**: Most modern AOSP kernels have ConfigFS mass storage support (`CONFIG_USB_CONFIGFS_MASS_STORAGE`) and a writable `/config/usb_gadget` or `/sys/kernel/config/usb_gadget`. It ships enabled (`=y`) in Android's Generic Kernel Image baseline.
- **Root Access Methods**: Works with the usual root solutions such as **Magisk**, **KernelSU**, or similar.

### SMB Requirements
- SMB requires the `SAMBA` package to be installed on the device. We recommend installation via `Termux` with the command :
```bash
pkg install samba
``` 


## How to Use

1.  **Root Access**: The app needs root to manage USB gadget functionality. Make sure your device is rooted.
2.  **Grant Permissions**: Allow root access when prompted on first launch.
3.  **Define access type**: Choose between USB and Network access (SMB)
4.  **Add an Image**: Tap the add (+) button and select a disk image (`.iso`, `.img`, etc.).
5.  **Connect to a PC**: Plug your device into a computer, the system will detect a new USB drive with the mounted image.
6.  **Unmount**: To remove the virtual drive, eject it directly from the app.

## Network sharing (SMB)

Settings > Network sharing (SMB) exposes phone folders and disk images to the local network as Windows/macOS/Linux shares (`\\<phone-ip>\<share>`), like a disk mapped over SMB.

- **Folders**: shared as they are (read-only by default, switch to read/write per share).
- **Images**: the image is loop-mounted by root and its filesystem is shared. An image that is mounted over USB cannot be shared, and an image shared over the network cannot be mounted over USB (the app refuses either way), because both sides writing to the same filesystem corrupts it.
- **Login**: empty password means guest access (anyone on the network); set a password to require the configured user.

The server is Samba, run as root by `assets/scripts/smb_start.sh`. **The binaries are not part of this repository.** The script looks for Samba in this order:

1. Bundled in the app: a self-contained arm64 build placed in `app/src/main/jniLibs/arm64-v8a/` as `libsmbd.so` (smbd) and `libsmbpasswd.so` (smbpasswd, only needed for password login).
2. Termux: install Termux (from F-Droid or GitHub, not the Play Store) and run `pkg install samba`. ISOdroid then runs `$PREFIX/bin/smbd` as root with Termux's libraries; no compiling needed.

Bundled binaries are named `lib*.so` so Android extracts them to the native library directory; the script runs them from there and sets `LD_LIBRARY_PATH` to that folder for any extra `lib*.so` it needs. The password is kept in the app's private storage and handed to the script through a private temporary file, never as a command-line argument. SMB traffic is not encrypted unless Samba is built with it and the client requests it, so use it on networks you trust.

## Note

New disk images are formatted in-app with the format from Settings (exFAT by default; FAT32, NTFS, ext4, F2FS or raw available, depending on your kernel's tools). FAT32 needs images of at least ~36MB.

More than 8 LUNs need a host rescan: the kernel may support up to 16, but Linux's `usb-storage` only scans LUNs 0-7 per device. Reveal the rest with (replace `host0` with the phone's host):
```bash
for l in 8 9 10 11 12 13 14 15; do
    echo "0 0 $l" | sudo tee /sys/class/scsi_host/host0/scan > /dev/null
done
```

## Warning

ISOdroid performs low-level operations that require root. Misuse can cause system instability. Use at your own risk. The developers are not responsible for any damage to your device.
