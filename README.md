smarthome
=========

My smart home code: Hubitat drivers, plus my old SmartThings apps kept for reference.

| Folder | Platform | Status |
|---|---|---|
| [`hubitat/`](hubitat/) | Hubitat Elevation | Active |
| [`smartthings/`](smartthings/) | SmartThings (Groovy) | Legacy, no longer runs on SmartThings |

## Hubitat: Smartwings Zigbee Shade

[`hubitat/smartwings-zigbee-shade.groovy`](hubitat/smartwings-zigbee-shade.groovy)

A driver for Smartwings Zigbee roller shade motors (tested on the WM25/L-Z). It fixes two gaps in Hubitat's built-in drivers:

- **Battery reads correctly.** Smartwings motors report battery as 0-100, but Hubitat's Generic Zigbee Shade driver assumes the Zigbee-standard 0-200 scale and halves it, so full batteries show about 50%.
- **Travel direction.** The built-in Smartwings Zigbee Shade driver has no direction setting. This driver has one, plus correct battery.

It also adds:

- **Set Level.** Shades work as dimmers in Groups and Scenes, Rule Machine and voice assistants. Level is the same as position: 100 = open, 0 = closed.
- **On/off state.** The driver reports on (open at all) or off (fully closed), and its On and Off commands open and close the shade. Classic dashboard Dimmer tiles show an icon and can be tapped to open or close. The driver doesn't declare the Switch capability, so voice assistants still treat it as a shade, not a light.

### Install

1. In Hubitat, go to **Drivers code** → **Add driver**, paste the contents of the `.groovy` file, and click **Save**.
2. On each shade's device page, set **Type** to **Smartwings Zigbee Shade (Custom)** and click **Save device**.
3. Click **Configure**, then **Refresh**.

### Settings

- **Travel direction:** *Normal* follows the Zigbee standard and is right for most Smartwings motors, including reverse-roll shades. Choose *Reversed* only if Open and Close are swapped. Note that this is the opposite of the Generic Zigbee Shade driver: shades that needed *Reversed* there usually need *Normal* here.
- **Battery report scale:** *0-100* for Smartwings. Choose *0-200* only if the battery reads about double the real level.

### For other platforms

The Smartwings quirks apply anywhere: battery percentage (Zigbee cluster `0x0001`, attribute `0x0021`) is reported on a 0-100 scale, and lift percentage (cluster `0x0102`, attribute `0x0008`) follows the Zigbee standard (0 = open, 100 = closed).

## SmartThings (legacy)

[`smartthings/virtual-thermostat.groovy`](smartthings/virtual-thermostat.groovy): "Virtual Thermostat - Nest without a Nest", a 2016 SmartApp that controls heating and cooling from multiple temperature sensors with mode-based setpoints and feels-like temperatures.

SmartThings retired Groovy SmartApps in 2022-23, so it no longer runs there. It's kept for reference.

## License

[GNU General Public License v3.0 or later](LICENSE). Parts of the thermostat app are derived from SmartThings' original Virtual Thermostat and Green Thermostat apps, whose notices and licenses apply to those parts.
