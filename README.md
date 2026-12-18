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
- **SMB**: Supports folder/image sharing on the local network via SMB (no Termux, no external dependency).

## Requirements

- **Device & Kernel**: Most modern AOSP kernels have ConfigFS mass storage support (`CONFIG_USB_CONFIGFS_MASS_STORAGE`) and a writable `/config/usb_gadget` or `/sys/kernel/config/usb_gadget`. It ships enabled (`=y`) in Android's Generic Kernel Image baseline.
- **Root Access Methods**: Works with the usual root solutions such as **Magisk**, **KernelSU**, or similar.

## How to Use

1.  **Root Access**: The app needs root to manage USB gadget functionality. Make sure your device is rooted.
2.  **Grant Permissions**: Allow root access when prompted on first launch.
3.  **Choose access type**: Use USB mass storage and/or Network sharing (SMB).
4.  **Add an Image**: Tap the add (+) button and select a disk image (`.iso`, `.img`, etc.).
5.  **Connect to a PC**: Plug your device into a computer, the system will detect a new USB drive with the mounted image.
6.  **Unmount**: To remove the virtual drive, eject it directly from the app.

## Network sharing (SMB)

Settings > Network sharing (SMB) exposes phone folders and disk images to the local network as Windows/macOS/Linux shares (`\\<phone-ip>\<share>`).

- **Folders**: shared as they are (read-only by default, switch to read/write per share).
- **Images**: the image is loop-mounted by root and its filesystem is shared. An image that is mounted over USB cannot be shared, and an image shared over the network cannot be mounted over USB (the app refuses either way), because both sides writing to the same filesystem corrupts it.
- **Login**: on first use the app generates a random 8-character password for the user `isodroid`. Both are shown in Settings > Network sharing (SMB) > Login and can be changed there. On Windows, enter them once when prompted and tick "Remember my credentials".
- **Guest access**: saving an empty password switches the server to guest mode, but this is **not recommended and usually does not work on Windows**. The bundled SMB server only accepts guest logons under the literal user name `Guest`, and refuses them when the client requires SMB signing (Windows 11 does). Any other user name is rejected, so Windows keeps asking for credentials. Linux and macOS clients are generally fine with guest mode. If you need password-less access on Windows, you must also allow insecure guest logons on the PC, and signing must not be required there.
- **Toggle / server start failures**: if the server fails to start when you enable a share, the share is reverted and the error is shown. Server scripts have a 30 s timeout so the UI never stays locked.

The SMB server is the [paltaio/rust-smb-server](https://github.com/paltaio/rust-smb-server) library (MIT), built as a small Android wrapper binary (`tools/isodroid-smbd`). The app ships the binary in `jniLibs/<abi>/libisodroid_smbd.so` and runs it as root from `assets/scripts/smb_start.sh`. No Termux package and no external Samba install is required.

Typical PC connection: mobile data on + USB/Wi-Fi tethering to the PC. The PC reaches the phone on the tether interface (for example `rndis0`, `ncm0`, `ap0`, `wlan1`) at an address like `192.168.42.129` or `192.168.43.1`. SMB traffic is intended for trusted local/tethered networks.

## Building the app

From the project root (PowerShell on Windows):

```powershell
.\gradlew.bat assembleDebug
```

The APK is written to `app\build\outputs\apk\debug\app-debug.apk`. On Linux/macOS use `./gradlew assembleDebug`.

## Building the SMB binary

The APK expects the server binary at:

- `app/src/main/jniLibs/arm64-v8a/libisodroid_smbd.so`
- `app/src/main/jniLibs/armeabi-v7a/libisodroid_smbd.so`

Local build (needs Rust target + Android NDK/cargo-ndk or zigbuild on your machine) or use GitHub Actions workflow `.github/workflows/build-smbd.yml` (`workflow_dispatch`) and place the produced artifacts into `app/src/main/jniLibs/<abi>/`.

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

## Licenses

- ISOdroid: MIT (see `LICENSE`).
- SMB server library: [paltaio/rust-smb-server](https://github.com/paltaio/rust-smb-server), MIT.