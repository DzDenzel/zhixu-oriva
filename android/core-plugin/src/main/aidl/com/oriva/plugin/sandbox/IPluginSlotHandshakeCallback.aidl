package com.oriva.plugin.sandbox;

interface IPluginSlotHandshakeCallback {
    void confirmSlotIdentity(in byte[] slotAuthNonce);
}
