package com.oriva.plugin.sandbox;

interface IPluginHostCallback {
    byte[] postHostMessage(long invocationId, long slotGenerationEpoch, in byte[] requestUtf8);
}
