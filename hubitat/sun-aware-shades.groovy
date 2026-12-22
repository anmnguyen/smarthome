/**
 *  Sun-Aware Shades
 *
 *  Copyright 2026 An Nguyen
 *  SPDX-License-Identifier: GPL-3.0-or-later
 *
 *  This program is free software: you can redistribute it and/or modify it under the terms of the
 *  GNU General Public License as published by the Free Software Foundation, either version 3 of the
 *  License, or (at your option) any later version. See <https://www.gnu.org/licenses/>.
 *
 *  Changelog:
 *    1.0.0 (2026-12-19) - Initial release.
 *
 *  Opens and closes window shades by time of day, and during the day closes the ones the sun is
 *  shining into when it's sunny (and, by default, warm) out:
 *    - Morning: open a set time before or after sunrise, but not before a set clock time (e.g. 8:00 AM).
 *    - Evening: close a set time before or after sunset, but no later than a set clock time (e.g. 7:00 PM).
 *    - Daytime: every 10 minutes, work out where the sun is (azimuth and elevation) from the hub's
 *      location. A shade closes for the sun when the sun is in front of its window AND it's not
 *      cloudy AND (unless "any temperature" is chosen) it's warm, and reopens when any of those
 *      stops being true.
 *    - Weather (temperature, cloud cover) comes from Open-Meteo (free, no API key). Only the hub's
 *      location, rounded to about 1 km, is sent.
 *    - If a shade is moved by anything else (remote, dashboard, voice), automation pauses for that
 *      shade until the next morning open or evening close.
 *    - Test mode logs what it would do without moving any shades.
 */

import groovy.transform.Field

definition(
    name: "Sun-Aware Shades",
    namespace: "anmnguyen",
    author: "An Nguyen",
    description: "Open and close shades by sunrise/sunset, and close shades the sun is shining into when it's warm and sunny.",
    category: "Convenience",
    iconUrl: "",
    iconX2Url: "",
    singleInstance: false
)

preferences {
    page(name: "mainPage")
}

// ---------------------------------------------------------------------------------------------
// Settings page
// ---------------------------------------------------------------------------------------------

def mainPage() {
    dynamicPage(name: "mainPage", title: "Sun-Aware Shades", install: true, uninstall: true) {
        section(header("&#x1F4CA; Current Status")) {
            paragraph statusHtml()
        }

        section(header("&#x1FA9F; Shades to Automate")) {
            input "shades", "capability.windowShade", title: "Shades to control", multiple: true,
                    required: true, submitOnChange: true
        }

        if (shades) {
            section(header("&#x1F9ED; Window Directions")) {
                paragraph "The compass direction the window looks out toward. A phone compass held flat " +
                        "against the glass, pointing outside, is close enough."
                shades.each { s ->
                    input "facing_${s.id}", "enum", title: "${s.displayName} faces",
                            options: directionOptions(), required: true
                }
            }
        }

        section(header("&#x1F305; Morning: Open Shades")) {
            input "openOffset", "enum", title: "Open at", options: offsetOptions("sunrise"),
                    defaultValue: "60"
            input "earliestOpen", "enum", title: "But not before", options: timeOptions(5, 12),
                    defaultValue: "08:00"
        }

        section(header("&#x2600;&#xFE0F; Daytime: Block Sun & Heat")) {
            input "blockWhen", "enum", title: "Block sun when", submitOnChange: true, defaultValue: "warm",
                    options: [["warm": "It's warm and sunny (for heat)"],
                              ["sunny": "It's sunny, any temperature (for glare, all year)"]]
            if (!anyTemp()) {
                input "warmTemp", "decimal", title: "Warm means at least (\u00B0${tempScale()})",
                        defaultValue: (tempScale() == "C" ? 24 : 75)
            }
            input "maxCloud", "number", title: "Sunny means cloud cover is at most (%)", range: "0..100", defaultValue: 40
            input "sunPos", "number", title: "Position when blocking sun (0 = fully closed, 100 = open)",
                    range: "0..100", defaultValue: 0
            input "sunAngle", "enum", title: "How directly the sun must hit the window", defaultValue: "75",
                    options: [["45": "Only straight on (within 45\u00B0)"],
                              ["60": "Mostly straight on (within 60\u00B0)"],
                              ["75": "Most angles (within 75\u00B0) - recommended"],
                              ["90": "Any angle, even glancing (within 90\u00B0)"]]
            input "minElevation", "enum", title: "Ignore the sun when it's this low in the sky", defaultValue: "5",
                    options: [["0": "Never ignore it (0\u00B0)"],
                              ["5": "Just above the horizon (5\u00B0) - recommended"],
                              ["15": "Low trees or fences block it (15\u00B0)"],
                              ["25": "Tall trees or buildings block it (25\u00B0)"]]
        }

        section(header("&#x1F319; Evening: Close Shades")) {
            input "closeOffset", "enum", title: "Close at", options: offsetOptions("sunset"),
                    defaultValue: "60"
            input "latestClose", "enum", title: "But no later than", options: timeOptions(15, 23),
                    defaultValue: "19:00"
        }

        section(header("&#x2699;&#xFE0F; Advanced")) {
            input "testMode", "bool", title: "Test mode: log what would happen, don't move shades",
                    defaultValue: true
            input "logEnable", "bool", title: "Debug logging", defaultValue: false
        }

    }
}

// ---------------------------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------------------------

def installed() {
    initialize()
}

def updated() {
    unsubscribe()
    unschedule()
    initialize()
}

def initialize() {
    if (atomicState.mode == null) atomicState.mode = [:]
    if (atomicState.lastMove == null) atomicState.lastMove = [:]
    if (atomicState.lastCmd == null) atomicState.lastCmd = [:]
    if (atomicState.override == null) atomicState.override = [:]

    subscribe(shades, "position", positionHandler)
    schedule("0 1 0 * * ?", "planDay")      // just after midnight: work out today's times
    schedule("0 */10 * * * ?", "tick")      // every 10 minutes: weather + sun check
    planDay()
    runIn(5, "tick")
    log.info "Sun-Aware Shades started${testMode ? ' in TEST MODE (shades will not move)' : ''}"
}

// ---------------------------------------------------------------------------------------------
// Daily schedule
// ---------------------------------------------------------------------------------------------

void planDay() {
    def ss = getSunriseAndSunset()
    if (!ss?.sunrise || !ss?.sunset) {
        log.warn "No sunrise/sunset: set the hub's location in Settings > Location"
        return
    }
    long openAt = Math.max(ss.sunrise.time + num("openOffset", 60) * 60000L,
            timeToday(earliestOpen ?: "08:00", location.timeZone).time)
    long closeAt = Math.min(ss.sunset.time + num("closeOffset", 60) * 60000L,
            timeToday(latestClose ?: "19:00", location.timeZone).time)
    state.openAt = openAt
    state.closeAt = closeAt

    if (openAt > now()) runOnce(new Date(openAt), "morningOpen")
    if (closeAt > now()) runOnce(new Date(closeAt), "eveningClose")
    logDebug "Today: open ${fmtTime(openAt)}, close ${fmtTime(closeAt)}"
}

void morningOpen() {
    atomicState.override = [:]
    log.info "Morning open"
    decide(true)
}

void eveningClose() {
    atomicState.override = [:]
    log.info "Evening close"
    shades.each { s -> move(s, 0, "closed", "evening close") }
}

boolean isDaytime() {
    Long openAt = state.openAt as Long
    Long closeAt = state.closeAt as Long
    return openAt && closeAt && now() >= openAt && now() < closeAt
}

// ---------------------------------------------------------------------------------------------
// Daytime sun + heat logic
// ---------------------------------------------------------------------------------------------

void tick() {
    if (!isDaytime()) return
    fetchWeather()   // decide() runs when the weather arrives
}

void fetchWeather() {
    if (location.latitude == null || location.longitude == null) {
        log.warn "No location: set the hub's location in Settings > Location"
        return
    }
    Map params = [
        uri    : "https://api.open-meteo.com",
        path   : "/v1/forecast",
        query  : [
            latitude        : round2(location.latitude),
            longitude       : round2(location.longitude),
            current         : "temperature_2m,cloud_cover",
            temperature_unit: (tempScale() == "C" ? "celsius" : "fahrenheit")
        ],
        timeout: 20
    ]
    asynchttpGet("weatherResponse", params)
}

void weatherResponse(resp, data) {
    if (resp.hasError() || resp.status != 200) {
        log.warn "Weather request failed: ${resp.hasError() ? resp.getErrorMessage() : resp.status}"
        return
    }
    def cur = resp.getJson()?.current
    if (cur?.temperature_2m == null || cur?.cloud_cover == null) {
        log.warn "Weather response missing data: ${resp.data}"
        return
    }
    state.weather = [temp: cur.temperature_2m as BigDecimal, cloud: cur.cloud_cover as Integer, at: now()]
    logDebug "Weather: ${state.weather.temp}\u00B0${tempScale()}, ${state.weather.cloud}% cloud"
    decide(false)
}

/**
 * Decide each shade's position.
 * force = true at the morning open: move every shade even if nothing changed.
 */
void decide(boolean force) {
    if (!isDaytime()) return
    Map sun = sunPosition()
    Map w = state.weather
    boolean fresh = w && (now() - (w.at as Long)) < 45 * 60000L
    BigDecimal warm = numDec("warmTemp", tempScale() == "C" ? 24 : 75)
    int cloudMax = num("maxCloud", 40)
    Map mode = atomicState.mode ?: [:]
    Map lastMove = atomicState.lastMove ?: [:]
    Map override = atomicState.override ?: [:]

    logDebug "Sun azimuth ${fmt1(sun.azimuth)}\u00B0, elevation ${fmt1(sun.elevation)}\u00B0"

    shades.each { s ->
        String id = "${s.id}"
        if (override[id]) {
            logDebug "${s.displayName}: paused (moved manually)"
            return
        }
        String cur = mode[id]
        boolean onWindow = sunOnWindow(s, sun)
        boolean block
        String why
        if (!fresh) {
            if (!force) return              // no recent weather: leave shades as they are
            block = false
            why = "morning open (no weather yet)"
        } else if (cur == "sun") {
            // Already blocking: a little slack so passing clouds don't flap the shade.
            block = onWindow && w.cloud <= cloudMax + 15 && (anyTemp() || w.temp >= warm - 3)
            why = block ? "sun still on window" : (!onWindow ? "sun moved off window" : (anyTemp() ? "cloudier now" : "cloudier or cooler now"))
        } else {
            block = onWindow && w.cloud <= cloudMax && (anyTemp() || w.temp >= warm)
            why = block ? "sun on window, ${w.temp}\u00B0${tempScale()}, ${w.cloud}% cloud" :
                    (force ? "morning open" : "no direct sun heat")
        }
        String want = block ? "sun" : "open"
        if (want == cur && !force) return
        Long last = (lastMove[id] ?: 0) as Long
        if (!force && now() - last < 20 * 60000L) {
            logDebug "${s.displayName}: wants ${want} but moved less than 20 min ago"
            return
        }
        move(s, block ? num("sunPos", 0) : 100, want, why)
    }
}

boolean sunOnWindow(s, Map sun) {
    def facing = facingOf(s)
    if (facing == null) return false
    return sun.elevation >= num("minElevation", 5) &&
            angleDiff(sun.azimuth as double, facing as double) <= num("sunAngle", 75)
}

// ---------------------------------------------------------------------------------------------
// Moving shades and noticing manual moves
// ---------------------------------------------------------------------------------------------

void move(s, int pos, String newMode, String why) {
    String id = "${s.id}"
    putMap("mode", id, newMode)
    putMap("lastMove", id, now())
    if (testMode) {
        log.info "[TEST] would set ${s.displayName} to ${pos}% (${why})"
        return
    }
    putMap("lastCmd", id, now())
    log.info "${s.displayName} -> ${pos}% (${why})"
    if (pos >= 100) s.open()
    else if (pos <= 0) s.close()
    else s.setPosition(pos)
}

void positionHandler(evt) {
    String id = "${evt.device.id}"
    Long lastCmd = ((atomicState.lastCmd ?: [:])[id] ?: 0) as Long
    if (now() - lastCmd < 3 * 60000L) return     // our own move still reporting in
    if (!isDaytime()) return                      // night moves don't matter: morning resets
    String m = (atomicState.mode ?: [:])[id]
    Integer expected = m == "sun" ? num("sunPos", 0) : (m == "open" ? 100 : (m == "closed" ? 0 : null))
    Integer pos = evt.value as Integer
    if (expected != null && Math.abs(pos - expected) < 5) return
    putMap("override", id, true)
    log.info "${evt.device.displayName} moved to ${pos}% by something else: pausing it until the next open/close"
}

// ---------------------------------------------------------------------------------------------
// Sun position (algorithm from SunCalc by Vladimir Agafonkin, BSD-2-Clause)
// ---------------------------------------------------------------------------------------------

Map sunPosition(long ms = now()) {
    double rad = Math.PI / 180d
    double lat = location.latitude as double
    double lon = location.longitude as double
    double d = ms / 86400000d - 0.5d + 2440588d - 2451545d       // days since J2000
    double M = rad * (357.5291d + 0.98560028d * d)                // solar mean anomaly
    double C = rad * (1.9148d * Math.sin(M) + 0.02d * Math.sin(2 * M) + 0.0003d * Math.sin(3 * M))
    double L = M + C + rad * 102.9372d + Math.PI                  // ecliptic longitude
    double e = rad * 23.4397d                                     // obliquity of the Earth
    double dec = Math.asin(Math.sin(e) * Math.sin(L))
    double ra = Math.atan2(Math.sin(L) * Math.cos(e), Math.cos(L))
    double phi = rad * lat
    double H = rad * (280.16d + 360.9856235d * d) + rad * lon - ra   // hour angle
    double alt = Math.asin(Math.sin(phi) * Math.sin(dec) + Math.cos(phi) * Math.cos(dec) * Math.cos(H))
    double az = Math.atan2(Math.sin(H), Math.cos(H) * Math.sin(phi) - Math.tan(dec) * Math.cos(phi))
    return [azimuth: ((az / rad) + 180d + 360d) % 360d, elevation: alt / rad]
}

double angleDiff(double a, double b) {
    double x = Math.abs(a - b) % 360d
    return x > 180d ? 360d - x : x
}

// ---------------------------------------------------------------------------------------------
// Status display
// ---------------------------------------------------------------------------------------------

String statusHtml() {
    if (location.latitude == null) return "Set the hub's location in Settings > Location first."
    Map sun = sunPosition()
    Map w = state.weather
    Map mode = atomicState.mode ?: [:]
    Map override = atomicState.override ?: [:]
    StringBuilder sb = new StringBuilder()
    sb << "<b>Sun now:</b> ${compass(sun.azimuth)} (${fmt1(sun.azimuth)}\u00B0), ${fmt1(sun.elevation)}\u00B0 above horizon<br>"
    if (w) {
        long mins = (now() - (w.at as Long)) / 60000L
        sb << "<b>Weather:</b> ${w.temp}\u00B0${tempScale()}, ${w.cloud}% cloud (${mins} min ago)<br>"
    } else {
        sb << "<b>Weather:</b> not fetched yet (fetched every 10 minutes during the day)<br>"
    }
    if (state.openAt) {
        sb << "<b>Today:</b> open ${fmtTime(state.openAt as Long)}, close ${fmtTime(state.closeAt as Long)}<br>"
    } else {
        sb << "<b>Today:</b> times are worked out after you click Done<br>"
    }
    if (testMode) sb << "<b>Test mode is on:</b> shades won't move; see Logs.<br>"
    if (shades) {
        String th = "style='padding:6px 14px;text-align:%s;border-bottom:2px solid rgba(128,128,128,.5)'"
        String td = "style='padding:6px 14px;text-align:%s;border-bottom:1px solid rgba(128,128,128,.25)'"
        sb << "<table style='margin-top:12px;border-collapse:collapse'><tr>" +
                "<th ${String.format(th, 'left')}>Shade</th><th ${String.format(th, 'center')}>Faces</th>" +
                "<th ${String.format(th, 'center')}>Sun on window</th><th ${String.format(th, 'center')}>State</th></tr>"
        shades.each { s ->
            Double facing = facingOf(s)
            String id = s.id.toString()
            String st = override[id] ? "paused (manual)" : (mode[id] ?: "-")
            sb << "<tr><td ${String.format(td, 'left')}>${s.displayName}</td>" +
                    "<td ${String.format(td, 'center')}>${facing != null ? compass(facing) : '?'}</td>" +
                    "<td ${String.format(td, 'center')}>${sunOnWindow(s, sun) ? 'yes' : 'no'}" +
                    "${facing != null ? " (${Math.round(angleDiff(sun.azimuth as double, facing as double))}\u00B0)" : ''}</td>" +
                    "<td ${String.format(td, 'center')}>${st}</td></tr>"
        }
        sb << "</table>"
    }
    return "<div style='line-height:1.7'>${sb}</div>"
}

// ---------------------------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------------------------

private void putMap(String name, String key, value) {
    Map m = (atomicState."${name}" ?: [:]) as Map
    m[key] = value
    atomicState."${name}" = m
}

// 16 compass points for the window-direction dropdowns: value = degrees, label = "NNE (22.5\u00B0)"
@Field static final List COMPASS_16 = ["N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
                                        "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"]

private List directionOptions() {
    return (0..15).collect { i ->
        BigDecimal deg = (i * 22.5G).stripTrailingZeros()
        String d = deg.toPlainString()
        [(d): "${COMPASS_16[i]} (${d}\u00B0)".toString()]
    }
}

// Section header: a sky-blue bar so sections stand out on the settings page
private String header(String text) {
    return "<div style='background:#3B82C4;color:#fff;padding:6px 12px;border-radius:6px;" +
            "font-weight:600;font-size:1.05em;margin-top:8px'>${text}</div>"
}

// Dropdown of minutes before/after sunrise or sunset: value = minutes (negative = before),
// label = "1 hour 30 min before sunrise"
private List offsetOptions(String event) {
    return [-180, -150, -120, -90, -75, -60, -45, -30, -15, 0,
            15, 30, 45, 60, 75, 90, 120, 150, 180].collect { int m ->
        int a = Math.abs(m)
        String amount = [a.intdiv(60) ? "${a.intdiv(60)} hour${a >= 120 ? 's' : ''}" : null,
                         a % 60 ? "${a % 60} min" : null].findAll().join(" ")
        String label = m == 0 ? "Right at ${event}" : "${amount} ${m < 0 ? 'before' : 'after'} ${event}"
        [(m.toString()): label.toString()]
    }
}

// Dropdown of clock times every 15 minutes from fromHour to toHour: value = "HH:mm", label = "7:15 PM"
private List timeOptions(int fromHour, int toHour) {
    List opts = []
    for (int h = fromHour; h <= toHour; h++) {
        for (int m = 0; m < 60; m += 15) {
            if (h == toHour && m > 0) break
            String value = String.format("%02d:%02d", h, m)
            String label = String.format("%d:%02d %s", (h % 12 == 0 ? 12 : h % 12), m, h < 12 ? "AM" : "PM")
            opts << [(value): label]
        }
    }
    return opts
}

private Double facingOf(s) {
    def v = settings["facing_${s.id}".toString()]
    return v == null ? null : (v as Double)
}

private int num(String name, int dflt) {
    def v = settings[name]
    return v == null ? dflt : (v as Integer)
}

// true when the user chose to block sun at any temperature (glare control all year)
private boolean anyTemp() {
    return settings.blockWhen == "sunny"
}

private BigDecimal numDec(String name, BigDecimal dflt) {
    def v = settings[name]
    return v == null ? dflt : (v as BigDecimal)
}

private String tempScale() {
    return location.temperatureScale ?: "F"
}

private BigDecimal round2(v) {
    return (v as BigDecimal).setScale(2, BigDecimal.ROUND_HALF_UP)
}

private String fmt1(v) {
    return String.format("%.1f", v as double)
}

private String fmtTime(Long ms) {
    return new Date(ms).format("h:mm a", location.timeZone)
}

private String compass(double deg) {
    return COMPASS_16[(int) Math.round(((deg % 360) + 360) % 360 / 22.5d) % 16]
}

private void logDebug(String msg) {
    if (logEnable) log.debug msg
}
