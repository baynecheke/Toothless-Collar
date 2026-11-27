# Collar watch settings — snapshot 2026-11-26 21:45 (EST)

Read over adb from the watch while it was on its charger, connected to home Wi-Fi.
Identifiers (serial, MAC addresses, SIM numbers, Wi-Fi name) are deliberately left out.
To refresh: `adb shell settings list global|secure|system`, `adb shell getprop`,
`adb shell dumpsys telephony.registry`, `adb shell dumpsys isub`, `adb shell cmd wifi status`.

## Device
| | |
|---|---|
| Model | Google Pixel Watch 2 (LTE, SKU GD2WG) |
| Software | Android 17 (API 37), build CP3A.260905.002.E1, security patch 2026-08-05 |
| Boot count | 5 |
| Collar app | v1.1, built 2026-11-26 08:34 (with satellite fix), installed 21:37 |
| Battery | 100%, charging, 38 °C |

## Connectivity
| Setting | Value | Notes |
|---|---|---|
| Airplane mode | off | |
| Wi-Fi | on, connected to home Wi-Fi (2.4 GHz, signal −64 dBm) | Off the charger Wear OS turns Wi-Fi off within seconds of the screen going dark |
| Wi-Fi scanning always available | **on** | Background scanning for location; the collar doesn't use it |
| Bluetooth | on | Paired phone link; no house beacon configured in the collar settings |
| Cellular radio (`cell_on`) | on | |
| Mobile data | on | `mobile_data_always_on` = off (Automatic: cellular only when no Wi-Fi/phone) |
| Data roaming | **off** | |
| Carrier | Google Fi eSIM (T-Mobile network codes 310-260/310-240), SIM loaded | |
| Cellular status at snapshot | **"No service — Google Fi"**: voice and data out of service, data carried over Wi-Fi (IWLAN) | History shows a few LTE in-service periods. Unknown whether this is the watch parking LTE while on Wi-Fi or a coverage/plan problem |
| Allowed network types | 2G/3G/LTE (incl. LTE CA) | |
| `enable_cellular_on_boot` | 0 | |

## Display and wake
| Setting | Value |
|---|---|
| Always-on display (`ambient_enabled`) | **off** |
| Tilt to wake / touch to wake (always-on) | off / off |
| Wake gesture (`wake_gesture_enabled`) | **on** |
| Double-tap to wake | **on** |
| Screen timeout | 10 s |
| Brightness | manual, 11 (low) |
| Stay awake while charging (developer option) | on |
| Screensaver on dock | on |

## Power and location
| Setting | Value | Notes |
|---|---|---|
| Battery Saver | off; turns on automatically at **15%**, off again above 25% | Battery Saver can limit GPS |
| Collar app battery exemption | yes (Doze whitelist) | |
| App standby | enabled (system default) | |
| Location | on, high accuracy (mode 3) | |
| Background location throttle | 10 min (system default; foreground service is exempt) | |
| Theater mode / Do Not Disturb | off / off | |

## Security and developer
| Setting | Value | Notes |
|---|---|---|
| Screen lock | **on** | After any restart, tracking waits until someone unlocks the watch once |
| Developer options | on | |
| Wireless debugging | on | How the computer reaches the watch (only while it's on Wi-Fi) |
| Auto time / time zone | on / on | |
