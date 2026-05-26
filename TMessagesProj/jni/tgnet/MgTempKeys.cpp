// MG: rotation and shortened lifetime of the temporary (PFS) keys, on top of the engine's sessions
// (ConnectionsManagerEngine.cpp). A passive observer reads the auth_key_id in front of every MTProto frame, so
// a temporary key that lives a day across several networks identifies the device.

#include "ConnectionsManager.h"
#include "EngineHost.h"
#include "Datacenter.h"
#include "FileLog.h"
#include "Request.h"

// Lifetimes tried in the reduced mode, in seconds. scripts/probe-temp-key-ttl.py: the server takes 60 s; an hour
// keeps the number of key exchanges low. The last one must be upstream's own lifetime (MG_TEMP_KEY_LIFETIME), so
// that the end of the ladder is the same as the mode being off.
static const int32_t REDUCED_TEMP_KEY_LADDER[] = {3600, 21600, MG_TEMP_KEY_LIFETIME};
static const int32_t REDUCED_TEMP_KEY_LADDER_SIZE = sizeof(REDUCED_TEMP_KEY_LADDER) / sizeof(int32_t);

int32_t ConnectionsManager::getEffectiveTempKeyExpiry() {
    return effectiveTempKeyExpireTime.load();
}

void ConnectionsManager::setReducedTempKeyMode(bool enabled) {
    if (reducedTempKeyEnabled.exchange(enabled) == enabled) {
        return;
    }
    reducedTempKeyLadderIdx.store(0);
    tempKeyRefusals.store(0);
    effectiveTempKeyExpireTime.store(enabled ? REDUCED_TEMP_KEY_LADDER[0] : MG_TEMP_KEY_LIFETIME);
    if (LOGS_ENABLED) DEBUG_D("account%d: reduced temporary key mode %s, lifetime %d s", instanceNum, enabled ? "on" : "off", effectiveTempKeyExpireTime.load());
}

// Drops every temporary key and the sessions talking under them. The permanent keys stay, so nobody is logged
// out; the requests in flight go again on the new sessions (processRequestQueue), which make one new key per address
// class. CDN sessions have no temporary key, and a session making a permanent key has none yet.
void ConnectionsManager::rotateTempAuthKeysInternal() {
    if (engine == nullptr) {
        return;
    }
    bool hadMain = false;
    for (auto iter = engine->sessions.begin(); iter != engine->sessions.end();) {
        EngineSession &session = iter->second;
        Datacenter *datacenter = getDatacenterWithId(session.datacenterId);
        if (session.keyMaker || (datacenter != nullptr && datacenter->isCdnDatacenter)) {
            iter++;
            continue;
        }
        hadMain = hadMain || session.main;
        engineReleaseSession(session);
        iter = engine->sessions.erase(iter);
    }
    engine->lastInvokeAfterRequest = 0;
    engine->temporaryKeysPending.clear();
    if (!engine->temporaryKeys.empty()) {
        engine->temporaryKeys.clear();
        engineSaveTemporaryKeys();
    }
    if (hadMain) {
        // It carries the updates, so it has to exist even with nothing to send.
        getEngineSession(getDatacenterWithId(currentDatacenterId), ConnectionTypeGeneric);
    }
    processRequestQueue();
}

void ConnectionsManager::rotateTempAuthKeys() {
    scheduleTask([&] {
        if (LOGS_ENABLED) DEBUG_D("account%d: rotating the temporary keys", instanceNum);
        rotateTempAuthKeysInternal();
    });
}

// The server refused a temporary key of `lifetime` seconds. `certain`: the engine already saw two refused binds in
// a row (PermanentKeyInvalid); otherwise the second refusal counts, one may be a clock or server glitch. Returns
// true when the shortened lifetime may be the reason: the next step of the ladder is tried, and the caller must not
// treat the permanent key as gone. Climbs are not kept across launches.
bool ConnectionsManager::onTempKeyRefused(int32_t lifetime, bool certain) {
    if (!reducedTempKeyEnabled.load()) {
        return false;
    }
    if (lifetime != effectiveTempKeyExpireTime.load()) {
        // Another session has already moved the ladder: this one is about to be replaced.
        return true;
    }
    if (!certain && tempKeyRefusals.fetch_add(1) + 1 < 2) {
        return true;
    }
    tempKeyRefusals.store(0);
    int32_t idx = reducedTempKeyLadderIdx.load() + 1;
    if (idx >= REDUCED_TEMP_KEY_LADDER_SIZE) {
        // Even upstream's lifetime is refused, so the lifetime is not the reason.
        if (LOGS_ENABLED) DEBUG_W("account%d: reduced temporary key lifetimes exhausted, mode off", instanceNum);
        setReducedTempKeyMode(false);
        if (delegate != nullptr) {
            delegate->onReducedTempKeyExhausted(instanceNum);
        }
        return false;
    }
    reducedTempKeyLadderIdx.store(idx);
    effectiveTempKeyExpireTime.store(REDUCED_TEMP_KEY_LADDER[idx]);
    if (LOGS_ENABLED) DEBUG_W("account%d: temporary key refused, lifetime raised to %d s", instanceNum, REDUCED_TEMP_KEY_LADDER[idx]);
    // Not here: the caller is handling an event of one of the sessions.
    rotateTempAuthKeys();
    return true;
}

void ConnectionsManager::onTempKeyBound() {
    tempKeyRefusals.store(0);
}
