# F1 Phone Controller

Use an Android phone as a wireless or wired controller for F1 25 on Windows.

- `F1Controller.apk` is the phone app: tilt steering, gradual pedals, gears, DRS, ERS, MFD pad, rumble and a live dashboard.
- `F1Receiver.exe` runs on the laptop and shows up in the game as an Xbox 360 controller.

Download both from **Releases > latest**.

## Set up (once)

1. Run `F1Receiver.exe` and press **Install gamepad driver**. This installs ViGEmBus, which is included.
2. Install `F1Controller.apk` on the phone and allow "Nearby devices" for Bluetooth.
3. In F1 25 open Settings > Telemetry: UDP Telemetry **On**, IP `127.0.0.1`, port `20777`, format 2025 or 2026.

## Connect

| Link | What to do |
|---|---|
| Wi-Fi | Put the phone and laptop on the same network. They find each other. |
| USB | Plug in the cable and turn on **USB tethering** on the phone. (Or USB debugging, if `adb` is installed.) |
| Bluetooth | Pair the phone in Windows settings, then choose **Bluetooth** in the receiver. |

Start the receiver before the game.

## Controls (F1 25 default Xbox layout)

| Phone | Pad | Game |
|---|---|---|
| Tilt | Left stick | Steer |
| THROTTLE / BRAKE | RT / LT | Slide up for more |
| + / − or volume keys | A / X | Gear up / down |
| DRS | Y | DRS, pit limiter |
| ERS | B | Overtake |
| REWIND | View | Flashback |
| RADIO, CAMERA, LOOK BACK | LB, RB, R3 | |

PAD switches to a full gamepad for the menus.

## Run or build it yourself

    python receiver/f1_receiver.py        # Python 3.8+, no packages needed
    python tests/test_protocol.py
    gradle :app:assembleRelease           # needs the Android SDK
