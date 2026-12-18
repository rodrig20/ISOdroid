# ISOdroid

ISOdroid turns an Android device into a USB mass-storage drive for a connected computer. With root access it mounts disk images (`.iso`, `.img`, ...) and presents them as USB LUNs. It can also share folders and images over SMB on the local network.

> [!IMPORTANT]
> **Status:** This application is currently in its **testing phase**. You might encounter bugs or unexpected behavior depending on your kernel configuration. If you find any issues, please feel free to [open an issue](https://github.com/rodrig20/ISOdroid/issues) with your device logs and kernel version.

## App preview

<p>
  <img src="docs/screenshots/home.png" width="48%" alt="Home screen">
  <img src="docs/screenshots/settings.png" width="48%" alt="Settings">
</p>

## Features

- **Mount Disk Images**: Pick any disk image and mount it as a virtual USB drive.
- **USB Gadget Control**: Turn the USB gadget on or off from the app. Active USB items drive its state.
- **Multiple Devices (LUNs)**: Export several images at once (the limit is set by the `FSG_MAX_LUNS` kernel macro).
- **Power Management**: Optionally suspend charging while connected to a laptop.
- **Manage Images**: Add or remove disk images and folders from the list.
- **Network sharing (SMB)**: Optional local network shares with a bundled server, no Termux or Samba install.
- **Modern Interface**: Built with Jetpack Compose and Material 3 for a clean, modern user experience.

## Requirements

- **Device & Kernel**: Most modern AOSP kernels have ConfigFS mass storage support (`CONFIG_USB_CONFIGFS_MASS_STORAGE`) and a writable `/config/usb_gadget` or `/sys/kernel/config/usb_gadget`. It ships enabled (`=y`) in Android's Generic Kernel Image baseline.
- **Root Access**: Works with the usual root solutions such as **Magisk**, **KernelSU**, or similar.

## How to Use

1. **Root access**: The app needs root to manage the USB gadget. Make sure your device is rooted.
2. **Grant permissions**: Allow root access when prompted on first launch.
3. **Add an image**: Tap the add (+) button and select a disk image (`.iso`, `.img`, ...) or a folder.
4. **Pick the transport**: Open the item's edit button and choose USB mass storage or Network (SMB). Folders are SMB-only.
5. **USB**: Plug in the cable and toggle the item. The first active USB item starts the gadget. Ejecting the last one stops it. If the host does not enumerate immediately, replug or rescan. The LUN is already mounted.
6. **SMB**: Toggle the item to publish it. Open it at `\\<phone-ip>\<share>` on Windows or `smb://<phone-ip>/<share>` on Linux and macOS. Login settings live in Settings > Network sharing (SMB).
7. **Stop sharing**: Toggle the item off to eject the USB LUN or remove the network share.

## USB mass storage

- The gadget follows active USB items, so there is no need to enable it separately.
- More than 8 LUNs need a host rescan: the kernel may support up to 16, but Linux's `usb-storage` only scans LUNs 0-7 per device. Reveal the rest with (replace `host0` with the phone's host):

  ```bash
  for l in 8 9 10 11 12 13 14 15; do
      echo "0 0 $l" | sudo tee /sys/class/scsi_host/host0/scan > /dev/null
  done
  ```

- New disk images are formatted with the format from Settings. Options are exFAT by default, FAT32, NTFS, ext4, F2FS or raw, depending on the kernel's tools. FAT32 needs images of at least ~36 MB.
- An image shared over SMB cannot be mounted over USB, and vice versa.

## Network sharing (SMB)

Settings > Network sharing (SMB) exposes folders and images to Windows, macOS and Linux clients. Use `\\<phone-ip>\<share>` on Windows and `smb://<phone-ip>/<share>` on Linux and macOS.

- **Folders** are shared as-is (read-only by default).
- **Images** are loop-mounted by root and shared as a filesystem. USB and SMB cannot use the same image at once, to avoid corrupting it.
- **Login**: on first use a random 8-character password is generated for the user `isodroid`. Both are shown in Settings > Network sharing (SMB) > Login and can be changed there. On Windows, enter them once when prompted and tick "Remember my credentials".
- **Guest access** (empty password) is not recommended: Windows 10/11 usually refuses it. Linux and macOS clients are generally fine with guest mode.
- **Address**: on tethered networks the PC reaches the phone on `rndis0`, `ncm0`, `ap0` or `wlan1` (for example `192.168.42.129`). SMB traffic is intended for trusted local networks.
- A failed start reverts the share and shows the error. The server scripts have a 30 s watchdog so the UI never stays locked.

The SMB server binary is bundled in `app/src/main/jniLibs/<abi>/` (built from [paltaio/rust-smb-server](https://github.com/paltaio/rust-smb-server), MIT). Rebuilding it is only needed when changing the server itself: use the `.github/workflows/build-smbd.yml` workflow (`workflow_dispatch`) and place the artifacts in that folder.

## Building the app

### Linux / macOS

```bash
./gradlew assembleDebug
```

### Windows (PowerShell)

```powershell
.\gradlew.bat assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk` on every platform.

## Warning

ISOdroid performs low-level operations that require root. Misuse can cause system instability. Use at your own risk. The developers are not responsible for any damage to your device.

## Licenses

- ISOdroid: MIT (see `LICENSE`).
- SMB server library: [paltaio/rust-smb-server](https://github.com/paltaio/rust-smb-server), MIT.
