# LoveYourself

**LoveYourself** is a high-performance, battery-efficient, and tamper-proof protection shield for Android. It combines "Zero-Service" background monitoring with on-device Machine Learning to ensure your digital environment stays safe and clean.

## 🛡️ Key Features

### ⚡ Zero-Service Architecture
Unlike traditional apps that drain battery with persistent background services, LoveYourself uses a **JobScheduler-based** model. It wakes up only when triggered by the system (e.g., when a new file is added or DNS settings change), making it nearly invisible to system resource monitors.

### 🔍 NSFW Media Watchdog (TFLite Powered)
- **Real-time Monitoring**: Automatically scans every new image and video added to the device storage.
- **Divide & Conquer Scanning**: Uses a recursive probing algorithm to analyze long movies in seconds. It only "zooms in" for a dense scan if a probe finds something suspicious.
- **On-Device AI**: Classification is performed locally using TensorFlow Lite—no data ever leaves your device.

### 🔒 Device Owner Lockdown
- **Anti-Tamper**: Enforces `DISALLOW_APPS_CONTROL`, preventing users from force-stopping the app, clearing its data, or manually toggling off permissions in Android Settings.
- **Permission Locking**: Force-grants and locks critical permissions (Storage, Notifications) using administrative authority.
- **DNS Enforcement**: Hardcodes and locks the **CleanBrowsing Family Filter** DNS system-wide to block adult domains at the network level.

### 🚫 Strike & Suspend (Kill Switch)
If a malicious file is detected while being viewed or downloaded, the app instantly **suspends/freezes** the responsible applications (e.g., Chrome, Gallery, VLC). This forces the system to drop file locks, allowing for a guaranteed and immediate purge of the prohibited content.

---

## 🚀 Getting Started

### Prerequisites
1. An Android device running Android 10 (API 29) or higher.
2. ADB installed on your computer.

### Installation
1. Install the APK on your device.
2. Connect the device to your PC and run the following ADB command to activate the protection:
   ```bash
   adb shell dpm set-device-owner com.example.loveyourself/.MyDeviceAdminReceiver
   ```
3. Open the app and grant the "All Files Access" permission when prompted.

---

## 🛠️ Built With
- **TensorFlow Lite**: On-device image classification.
- **JobScheduler**: Efficient background task management.
- **Device Policy Manager**: Enterprise-grade security and lockdown.

## ⚖️ License
This project is licensed under the MIT License - see the [LICENSE](LICENSE) file for details.

## ⚠️ Disclaimer
This application is designed for personal protection and requires high-level system permissions (**Device Owner**). Use it responsibly. The developers are not responsible for any data loss resulting from the automated purging of prohibited content.
