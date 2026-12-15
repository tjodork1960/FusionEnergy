import groovy.json.JsonSlurper
import groovy.json.JsonOutput

metadata {
    definition(name: "Fusion Energy Main", namespace: "your_namespace", author: "Tim") {
        capability "Refresh"
        capability "Initialize"

        attribute "rawData", "string"
        attribute "ctList", "string"
        attribute "wattsSummary", "string"
        attribute "driverVersion", "string"
		attribute "counter","Number"
    }

    preferences {
        input("brokerUrl", "text", title: "MQTT Broker URL", defaultValue: "tcp://192.168.1.62:1883")
        input("mqttTopic", "text", title: "MQTT Topic", defaultValue: "hubitat/sem_meter/#")
        input("debugEnable", "bool", title: "Enable debug logging?", defaultValue: true)
    }
}

def getDriverVersion() {
    return "v1.0.4"  // v1.0.4: reconnect backoff (1 min doubling to 30 min), one reconnect at a time (hub load fix when the broker is down); v1.0.3: per-message log only with debug logging on; v1.0.2: mqttWatchdog collapses duplicate schedules (hub load fix)
    // only send burst of anyShown
}

def installed() {
    initialize()
    sendEvent(name: "driverVersion", value: getDriverVersion())
}

def updated() { 
    unschedule()
    disconnectMqtt()
    initialize()
    sendEvent(name: "driverVersion", value: getDriverVersion())
}

def initialize() {
    log.info "Initializing MQTT connection to ${brokerUrl} topic ${mqttTopic}"
    if (!brokerUrl || !mqttTopic) return

    // unschedule() BEFORE connecting (v1.0.4): it used to run after, so when
    // the first connect failed, the retry it had just scheduled was cancelled.
    unschedule()
    state.reconnectFailures = 0
    state.nextReconnectAt = 0
    schedule("0 0 0 * * ?", midnightReset)
    runEvery1Hour(hourlyDeltaUpdate)
    runEvery5Minutes("mqttWatchdog")                /*ADDED TO RESTART */
    connectToMqtt()

    if (debugEnable) runIn(1500, disableDebug)
}

/* -------------------- MQTT MANAGEMENT -------------------- */
// Why the backoff (v1.0.4, 2026-12-14): a connect to a broker that isn't
// there blocks for ~7 s on one of the hub's few worker threads. v1.0.3
// retried every 60 s forever, and the watchdog started extra reconnects on
// top, so with the broker PC off for a day this one driver (plus the other
// MQTT drivers doing the same) kept the hub at "severe" load. Now: one
// pending reconnect at a time, 1, 2, 4, 8, 16 then 30 min apart, reset on
// success. After the broker comes back it can take up to 30 min to
// reconnect; press Initialize on the device to reconnect at once.

long reconnectDelaySeconds(int failures) {
    long delay = 60L * (1L << Math.min(failures, 5))   // 60, 120, 240, 480, 960, 1920
    return Math.min(delay, 1800L)
}

boolean reconnectPending() {
    return (state.nextReconnectAt ?: 0) > now()
}

def scheduleReconnect(String why) {
    if (reconnectPending()) return     // one at a time: a retry is already booked
    int failures = (state.reconnectFailures ?: 0) as int
    long delay = reconnectDelaySeconds(failures)
    state.nextReconnectAt = now() + delay * 1000
    log.warn "MQTT: ${why}. Next reconnect in ${delay / 60} min (failure ${failures + 1})."
    runIn(delay, reconnectMqtt)
}

boolean connectToMqtt() {
    try {
        interfaces.mqtt.connect(brokerUrl, "hubitat_${device.id}", null, null)
        interfaces.mqtt.subscribe(mqttTopic)
        log.info "Connected to MQTT broker at ${brokerUrl}"
        state.reconnectFailures = 0
        state.nextReconnectAt = 0
        return true
    } catch (e) {
        scheduleReconnect("connect to ${brokerUrl} failed: ${e.message}")
        state.reconnectFailures = (state.reconnectFailures ?: 0) + 1
        if (state.reconnectFailures == 3) notifyFailure()
        return false
    }
}

def disconnectMqtt() {
    try { interfaces.mqtt.disconnect() } catch (e) { log.warn e.message }
}

def mqttClientStatus(String status) {
    if (debugEnable) log.debug "MQTT Status: ${status}"
    // A failed connect also reports an Error status here; scheduleReconnect()
    // ignores it when that failure already booked the next retry.
    if (status.startsWith("Error")) scheduleReconnect("status ${status}")
}

def reconnectMqtt() {
    state.nextReconnectAt = 0
    log.info "MQTT: reconnecting"
    disconnectMqtt()
    pauseExecution(500)    // give Hubitat time to release the socket
    if (connectToMqtt()) log.info "MQTT: reconnect successful"
}

def mqttWatchdog() {
    // Defensive self-heal (added 2026-10-14): confirmed live that duplicate
    // copies of this same runEvery5Minutes schedule can pile up (13 seen
    // after just ~4 hours of uptime, not weeks as first assumed), each one
    // firing independently and pushing the hub toward severe load / Zigbee
    // radio dropouts. Collapsing back to exactly one registration on every
    // single run, regardless of how a duplicate got there, is cheap
    // insurance against whatever the underlying scheduler quirk is.
    unschedule("mqttWatchdog")
    runEvery5Minutes("mqttWatchdog")

    if(!state.lastMsg) {
        // No messages yet — nothing to check
        return
    }

    long age = now() - state.lastMsg
    long threshold = 1000 * 60 * 5  // 5 minutes of silence

    // Books a reconnect instead of connecting here (v1.0.4), so the watchdog
    // never adds a second attempt on top of one that is already waiting.
    if(age > threshold && !reconnectPending()) {
        scheduleReconnect("watchdog: no messages for ${(age / 60000) as long} min")
    }
}

def notifyFailure() {
    def msg = "MQTT reconnect failed after 3 attempts on ${device.displayName}"
    log.error msg
}


/* -------------------- MQTT PARSE -------------------- */
import groovy.json.JsonSlurper

def safeDecode(String input) {
    try {
        return new String(input.decodeBase64(), "UTF-8")
    } catch (Exception e) {
        return input  // fallback to plain text
    }
}

def parse(String message) {
    if (!message) {
        log.warn "Message false -exiting parse immediately"
        return
    } else {
        // Debug only (v1.0.3): logged every message as INFO, ~6,000 base64
        // lines a day in the hub log with no way to turn it off.
        if (debugEnable) log.debug "Message received is ${message}"
    }
           
    /* TRACK LAST MSG TIMESTAMP */
    state.lastMsg = now()
    
    def rawTopic = null
    def rawPayload = null

    if (message.contains("topic:") && message.contains("payload:")) {
        def topicStart = message.indexOf("topic:")
        def payloadStart = message.indexOf("payload:")
        rawTopic = message.substring(topicStart + 6, payloadStart).trim()
        rawPayload = message.substring(payloadStart + 8).trim()
    } else {
        log.warn "Message format unexpected: ${message}"
        return
    }

    def decodedTopic = safeDecode(rawTopic)
    def decodedPayload = safeDecode(rawPayload)

    if (debugEnable) {
 //       log.debug "Decoded topic: ${decodedTopic}"
        log.debug "Decoded payload: ${decodedPayload}"
    }

    def json = null
    try {
        json = new JsonSlurper().parseText(decodedPayload)
    } catch (Exception e) {
        log.warn "JSON parsing failed: ${e.message}"
        return
    }

    def ctName = json.ct?.toString()
    def power  = (json.power instanceof Number) ? json.power as BigDecimal : null
    def energy = (json.energy_in instanceof Number) ? json.energy_in as BigDecimal : null
    def counter = (json.counter instanceof Number) ? json.counter as BigDecimal : null
//    if (!ctName || power == null || energy == null || counter == null) {
//        log.warn "Issue with ctname,power,energy or counter"
//		return
//	}
    if (!ctName) {
        log.warn "Issue with ctname"
		return
    } else {
        if (power == null) {
            log.warn "Issue with power for ${ctName}"
        }
        if (energy == null ) {
            log.warn "Issue with energy for ${ctName}"
        }
        if (counter == null ) {
            log.warn "Issue with counter for ${ctName}"
        }
    }
    
    def nowMs = now()
    state.lastUpdateMap = state.lastUpdateMap ?: [:]
    def lastCtUpdate = state.lastUpdateMap[ctName] ?: 0
    if (nowMs - lastCtUpdate < 1000) {
        log.warn "Skipping ${ctName} update — too soon after last (${nowMs - lastCtUpdate} ms)"
        return
    }
    state.lastUpdateMap[ctName] = nowMs

    def safeDNI   = "fusion_ct_" + ctName.replaceAll(/[^A-Za-z0-9_]/, "_")
    def safeLabel = "CT " + ctName.replaceAll(/[^A-Za-z0-9_ ]/, "_")

    def child = getChildDevice(safeDNI)

    if (!child) {
        try {
            log.debug "Trying to create child: ${safeDNI}"
            child = addChildDevice(
                "your_namespace",
                "Fusion CT Child",
                safeDNI,
                [label: safeLabel,isComponent:false]
            )
            if (child) {
                def childIndex = getChildDevices().size()
                log.debug "✅ Created the ${childIndex}${ordinalSuffix(childIndex)} child device: ${safeLabel} (${safeDNI})"
            } else {
                log.warn "❌ addChildDevice returned null for ${safeDNI}"
            }

        } catch (Exception e) {
            log.warn "Child already exists or creation failed for ${safeDNI}: ${e.message}"
            child = getChildDevice(safeDNI)  // fallback in case it was just slow to register
            if (!child) return  // skip update if still not found
        }
    }
 
    if (child.hasCommand("updated")) {
        child.updateSetting("debugEnable", [value: debugEnable, type: "bool"])
    }

    child.updatePower(power)
    child.updateEnergy(energy)
    child.updateCounter(counter)


    def ctList = state.ctList ?: []
    if (!(ctName in ctList)) {
        ctList << ctName
        state.ctList = ctList
        sendEvent(name: "ctList", value: JsonOutput.toJson(ctList))
    }

    state.ctLastUpdated = state.ctLastUpdated ?: [:]
    state.ctLastUpdated[ctName] = now()

    updateWattsSummary()
    updateBurstSummary()
}
/* -------------------- WATTS SUMMARY -------------------- */

def updateWattsSummary() {
    def summary = "<b>Watts by Circuit</b><br>"
    def ctList = state.ctList ?: []
    def nowMs = now()

    // Collect CTs with power for sorting
    def ctPowerList = ctList.collect { ctName ->
        def safeDNI = "fusion_ct_" + ctName.replaceAll(/[^A-Za-z0-9_]/, "_")
        def child = getChildDevice(safeDNI)
        def power  = (child?.currentValue("power") != null) ? child.currentValue("power") : 0
        def energy = (child?.currentValue("energy") != null) ? child.currentValue("energy") : 0
        def burst = (child?.currentValue("burstCounter") != null) ? child.currentValue("burstCounter") : 0
        [ctName: ctName, power: power, energy: energy]
    }

    // Sort descending by power
    ctPowerList.sort { -it.power }

    // Build summary table
    ctPowerList.each { entry ->
        def ctName = entry.ctName
        def power  = entry.power
        def energy = entry.energy
        def lastTs = state.ctLastUpdated?.get(ctName) ?: 0
        def stale = (nowMs - lastTs) > 300000
        def displayName = stale ? "${ctName} ⚠️" : ctName

        summary += "${displayName}: ${String.format('%.1f', power.toDouble())} W / ${String.format('%.2f', energy.toDouble())} kWh<br>"
    }

    sendEvent(name: "wattsSummary", value: summary)
}

/* -------------------- BURST SUMMARY -------------------- */


/* -------------------- BURST SUMMARY (skips Main & ProjectMeter, only > 4) -------------------- */

def updateBurstSummary() {
    def summary = "<b>Burst Counter by Circuit</b><br>"
    def ctList = state.ctList ?: []
    def nowMs = now()

    // Exact-name skips (case-insensitive version shown below in "Optional tweaks")
    def skipNames = ["Main", "Main2","ProjectedMeter"] as Set

    // Build entries safely
    def ctBurstList = ctList.collect { ctName ->
        // Skip unwanted names early
        if (skipNames.contains(ctName)) return null

        // Use a plain string pattern to avoid regex literal issues
        def safeDNI = "fusion_ct_" + ctName.replaceAll("[^A-Za-z0-9_]", "_")
        def child = getChildDevice(safeDNI)

        // Read raw attributes (default to 0 if missing)
        def rawBurst  = (child?.currentValue("burstCounter") != null) ? child.currentValue("burstCounter") : 0
        def rawPower  = (child?.currentValue("power")        != null) ? child.currentValue("power")        : 0
        def rawEnergy = (child?.currentValue("energy")       != null) ? child.currentValue("energy")       : 0

        // Normalize to numbers safely (avoid complex expressions inside map literals)
        def burstVal  = rawBurst?.toString()?.isNumber()  ? rawBurst.toString().toBigDecimal()  : 0G
        def powerVal  = rawPower?.toString()?.isNumber()  ? rawPower.toString().toBigDecimal()  : 0G
        def energyVal = rawEnergy?.toString()?.isNumber() ? rawEnergy.toString().toBigDecimal() : 0G

        // Return a simple map
        [
            ctName: ctName,
            burst : burstVal,
            power : powerVal,
            energy: energyVal
        ]
    }.findAll { it != null }  // drop skipped entries

    // Sort descending by burst
    ctBurstList.sort { -it.burst }

    def anyShown  = false
    def threshold = 4  // only show if burstCounter > 4

    // Build summary rows
    ctBurstList.each { entry ->
        if (entry.burst > threshold) {
            def ctName = entry.ctName

            // Stale marker based on last update timestamp (5 minutes)
            def lastTs = state.ctLastUpdated?.get(ctName) ?: 0
            def stale  = (nowMs - lastTs) > 300000
            def displayName = stale ? "${ctName} [STALE]" : ctName   // use ASCII to avoid emoji parser issues

            // Precompute formatted values to keep GStrings simple
            def burstCount = (entry.burst as long)
            def powerW     = String.format('%.1f', entry.power.toDouble())
            def energyKWh  = String.format('%.2f', entry.energy.toDouble())

            summary += "${displayName}: ${burstCount} bursts / ${powerW} W / ${energyKWh} kWh<br>"
            anyShown = true
        }
    }

    // Optional: message when no circuits meet the threshold
    //if (!anyShown) {
    //    summary += "<i>No circuits exceeded burst count > 4</i><br>"
     //  }

    if (anyShown) {
        // Publish to attribute for dashboard/tile use
        sendEvent(name: "burstSummary", value: summary)
    }
}

/* -------------------- SUPPORT -------------------- */

def refresh() { if (debugEnable) log.debug "Refresh called" }
def midnightReset() { }
def hourlyDeltaUpdate() { }
def disableDebug() {
    device.updateSetting("debugEnable", [value: false, type: "bool"])
    log.info "Parent debug logging disabled"
}

String ordinalSuffix(int number) {
    if (number % 100 in [11, 12, 13]) return "th"
    switch (number % 10) {
        case 1: return "st"
        case 2: return "nd"
        case 3: return "rd"
        default: return "th"
    }
}
