/**
 *  Smartwings Zigbee Shade (Custom)
 *
 *  Copyright (c) 2026 An Nguyen
 *  SPDX-License-Identifier: GPL-3.0-or-later
 *  This program is free software: you can redistribute it and/or modify it under the terms of the
 *  GNU General Public License as published by the Free Software Foundation, either version 3 of the
 *  License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY.
 *  See <https://www.gnu.org/licenses/>.
 *
 *  Changelog:
 *    1.0.0 (2026-12-18) - Initial release: battery fix (0-100 scale), travel direction, setLevel.
 *    1.1.0 (2026-12-18) - Report a "switch" on/off state (on = open at all) and add on/off commands,
 *                         without the Switch capability, so Dimmer tiles show an icon.
 *
 *  Custom driver for Smartwings Zigbee shade motors (e.g. WM25/L-Z) that combines:
 *    - Travel direction (Normal / Reversed), like Hubitat's Generic Zigbee Shade
 *    - Battery reported on the scale the motor actually uses (0-100 by default),
 *      instead of the Zigbee-standard 0-200 half-percent scale that halves the reading
 *
 *  Also supports SwitchLevel (setLevel = setPosition) so shades work as dimmers in Groups and Scenes.
 *
 *  Hubitat position convention: 100 = open, 0 = closed.
 *  Zigbee Window Covering lift percentage (0x0102 / 0x0008): 0 = open, 100 = closed.
 */

import groovy.transform.Field
import hubitat.zigbee.zcl.DataType

@Field static final int CLUSTER_POWER = 0x0001
@Field static final int ATTR_BATTERY_PCT = 0x0021
@Field static final int CLUSTER_WINDOW_COVERING = 0x0102
@Field static final int ATTR_LIFT_PCT = 0x0008
@Field static final int CMD_STOP = 0x02
@Field static final int CMD_GO_TO_LIFT_PCT = 0x05

metadata {
    definition(name: "Smartwings Zigbee Shade (Custom)", namespace: "anmnguyen", author: "An Nguyen") {
        capability "Actuator"
        capability "Sensor"
        capability "WindowShade"
        capability "SwitchLevel"
        capability "Battery"
        capability "Refresh"
        capability "Configuration"

        // On/off state without the Switch capability, so dashboard Dimmer tiles show an icon and
        // tapping them opens/closes the shade, while voice assistants still see a shade, not a light.
        attribute "switch", "enum", ["on", "off"]
        command "on"
        command "off"

        fingerprint profileId: "0104", inClusters: "0000,0001,0003,0004,0005,0102", outClusters: "0019",
                manufacturer: "Smartwings", model: "WM25/L-Z", deviceJoinName: "Smartwings Shade"
    }

    preferences {
        input name: "travelDirection", type: "enum", title: "Travel direction",
                description: "Normal = Zigbee standard (most Smartwings motors, including reverse-roll shades). Choose Reversed only if Open and Close are swapped.",
                options: ["Normal", "Reversed"], defaultValue: "Normal"
        input name: "batteryScale", type: "enum", title: "Battery report scale",
                description: "Smartwings motors report 0-100. Choose 0-200 only if the battery reads about double the real level.",
                options: [["0-100": "0-100 (Smartwings)"], ["0-200": "0-200 (Zigbee standard, halves the raw value)"]],
                defaultValue: "0-100"
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
        input name: "txtEnable", type: "bool", title: "Enable descriptionText logging", defaultValue: true
    }
}

// ---------- lifecycle ----------

void installed() {
    log.info "${device.displayName} installed"
}

void updated() {
    log.info "${device.displayName} preferences updated (travel direction: ${travelDirectionSetting()}, battery scale: ${batteryScaleSetting()})"
    if (logEnable) runIn(1800, "logsOff")
    sendZigbee(refresh())
}

void logsOff() {
    log.warn "${device.displayName} debug logging disabled"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

List<String> configure() {
    log.info "${device.displayName} configuring reporting"
    List<String> cmds = []
    cmds += zigbee.configureReporting(CLUSTER_WINDOW_COVERING, ATTR_LIFT_PCT, DataType.UINT8, 0, 600, 1)
    cmds += zigbee.configureReporting(CLUSTER_POWER, ATTR_BATTERY_PCT, DataType.UINT8, 600, 21600, 2)
    cmds += refresh()
    return cmds
}

List<String> refresh() {
    logDebug "refresh"
    return zigbee.readAttribute(CLUSTER_WINDOW_COVERING, ATTR_LIFT_PCT) +
            zigbee.readAttribute(CLUSTER_POWER, ATTR_BATTERY_PCT)
}

// ---------- commands ----------

List<String> open() {
    return setPosition(100)
}

List<String> close() {
    return setPosition(0)
}

// on = open, off = close (plain commands; see the "switch" attribute note in metadata)
List<String> on() {
    return open()
}

List<String> off() {
    return close()
}

List<String> setPosition(value) {
    Integer pos = clamp(value as Integer)
    Integer current = (device.currentValue("position") ?: 0) as Integer
    if (pos > current) {
        sendEvent(name: "windowShade", value: "opening")
    } else if (pos < current) {
        sendEvent(name: "windowShade", value: "closing")
    }
    Integer lift = toDeviceLift(pos)
    logDebug "setPosition ${pos} -> device lift ${lift}"
    return zigbee.command(CLUSTER_WINDOW_COVERING, CMD_GO_TO_LIFT_PCT, zigbee.convertToHexString(lift, 2))
}

// SwitchLevel: lets the shade act as a dimmer in Groups, Scenes and voice assistants.
// Level is the same as position (100 = open, 0 = closed); duration is ignored.
List<String> setLevel(value, duration = null) {
    return setPosition(value)
}

List<String> startPositionChange(String direction) {
    if (direction == "open") return open()
    if (direction == "close") return close()
    log.warn "${device.displayName} unknown direction '${direction}'"
    return []
}

List<String> stopPositionChange() {
    logDebug "stop"
    return zigbee.command(CLUSTER_WINDOW_COVERING, CMD_STOP) +
            zigbee.readAttribute(CLUSTER_WINDOW_COVERING, ATTR_LIFT_PCT, [:], 1500)
}

// ---------- parsing ----------

List parse(String description) {
    logDebug "parse: ${description}"
    Map descMap = zigbee.parseDescriptionAsMap(description)
    if (!descMap) return []

    if (descMap.attrInt != null) {
        handleAttribute(descMap.clusterInt as Integer, descMap.attrInt as Integer, descMap.value as String)
    }
    descMap.additionalAttrs?.each { Map extra ->
        Integer attr = extra.attrInt != null ? extra.attrInt as Integer :
                (extra.attrId ? Integer.parseInt(extra.attrId as String, 16) : null)
        if (attr != null) handleAttribute(descMap.clusterInt as Integer, attr, extra.value as String)
    }
    return []
}

private void handleAttribute(Integer cluster, Integer attr, String hexValue) {
    if (cluster == null || attr == null || !hexValue) return

    if (cluster == CLUSTER_WINDOW_COVERING && attr == ATTR_LIFT_PCT) {
        Integer lift = Integer.parseInt(hexValue, 16)
        if (lift > 100) {
            logDebug "ignoring invalid lift value ${lift}"
            return
        }
        Integer pos = fromDeviceLift(lift)
        String shade = pos == 100 ? "open" : (pos == 0 ? "closed" : "partially open")
        logText "position is ${pos}% (device lift ${lift})"
        sendEvent(name: "position", value: pos, unit: "%", descriptionText: "${device.displayName} position is ${pos}%")
        sendEvent(name: "level", value: pos, unit: "%", descriptionText: "${device.displayName} level is ${pos}%")
        sendEvent(name: "windowShade", value: shade, descriptionText: "${device.displayName} is ${shade}")
        sendEvent(name: "switch", value: pos > 0 ? "on" : "off")
    } else if (cluster == CLUSTER_POWER && attr == ATTR_BATTERY_PCT) {
        Integer raw = Integer.parseInt(hexValue, 16)
        if (raw == 0xFF) {
            logDebug "ignoring invalid battery value"
            return
        }
        Integer pct = batteryScaleSetting() == "0-200" ? (Math.round(raw / 2.0d) as Integer) : raw
        pct = clamp(pct)
        logText "battery is ${pct}% (raw ${raw}, scale ${batteryScaleSetting()})"
        sendEvent(name: "battery", value: pct, unit: "%", descriptionText: "${device.displayName} battery is ${pct}%")
    }
}

// ---------- helpers ----------

private String travelDirectionSetting() {
    return settings?.travelDirection ?: "Normal"
}

private String batteryScaleSetting() {
    return settings?.batteryScale ?: "0-100"
}

private boolean isReversed() {
    return travelDirectionSetting() == "Reversed"
}

// Hubitat position (100 = open) -> Zigbee lift percentage (0 = open), honoring travel direction
private Integer toDeviceLift(Integer pos) {
    return isReversed() ? pos : 100 - pos
}

// Zigbee lift percentage -> Hubitat position, honoring travel direction
private Integer fromDeviceLift(Integer lift) {
    return isReversed() ? lift : 100 - lift
}

private Integer clamp(Integer value) {
    return Math.max(0, Math.min(100, value ?: 0))
}

private void sendZigbee(List<String> cmds) {
    if (cmds) sendHubCommand(new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE))
}

private void logDebug(String msg) {
    if (logEnable) log.debug "${device.displayName} ${msg}"
}

private void logText(String msg) {
    if (txtEnable != false) log.info "${device.displayName} ${msg}"
}
