# DIYDIAG – Android app for a K+DCAN cable on a BMW E46

Works with CH340 cables (like yours) and FTDI cables.

## What it does
- **Connect cable**: finds the cable, asks for USB permission and opens it.
- **Read engine codes**: wakes the engine computer over the K-line (standard OBD, ISO 9141-2 or KWP2000), then shows the check-engine light state and the stored and pending codes with descriptions.
- **Clear engine codes**: asks you to confirm, clears the codes, then rescans automatically.
- **Rescan**: reads the codes again.
- **Find modules**: asks the common E46 modules (DME, DSC/ABS, airbags, cluster, lights, body, climate, immobiliser) over BMW's DS2 protocol. It shows which ones answer and their part numbers, with **Faults** and **Clear** buttons on each.
- **Log**: shows every byte sent and received. Use Copy log and send it to me if something doesn't work.

## Build and install
1. On a PC, install **Android Studio** (free).
2. Unzip this folder and choose **File > Open** on the `DiyDiag` folder. Wait for Gradle to sync. The first time it downloads everything it needs.
3. On the tablet, turn on **Developer options** (Settings > About > tap Build number 7 times), then turn on **USB debugging**.
4. Plug the tablet into the PC, pick it from the device list at the top of Android Studio and press **Run ▶**. The app installs and opens.

If Gradle says it can't find `usb-serial-for-android:3.8.1`, change the version in `app/build.gradle.kts` to the latest release listed on its GitHub page.

## Using it on the car
1. Cable into the car and the tablet (through the OTG adapter).
2. Ignition to **position 2** with the engine off.
3. Open DIYDIAG, tap **Connect cable** and tap **OK** on the permission pop-up.
4. Tap **Read engine codes**. Waking the engine computer takes about 5 seconds.

## If nothing answers
- Flip the switch on the cable, if it has one. E46s need pins 7 and 8 joined (K-line mode).
- Untick **Power cable K-line with DTR** and try again.
- Copy the log and send it to me.

## Known limits (v0.1)
- DS2 fault memory is shown as raw bytes for now. Each module has its own fault table, which comes next.
- Some engine computers (like the N42's) may not answer DS2 and only respond to standard OBD. That's normal.
