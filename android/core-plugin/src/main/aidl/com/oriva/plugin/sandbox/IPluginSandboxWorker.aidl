package com.oriva.plugin.sandbox;

import android.os.ParcelFileDescriptor;
import com.oriva.plugin.sandbox.IPluginHostCallback;
import com.oriva.plugin.sandbox.IPluginSlotHandshakeCallback;

interface IPluginSandboxWorker {
    void handshakeHost(in byte[] slotAuthNonce, IPluginSlotHandshakeCallback callback);

    byte[] evaluate(
        long invocationId,
        long slotGenerationEpoch,
        String pluginId,
        String artifactSha256,
        String dataScopeDigest,
        String entryPoint,
        in ParcelFileDescriptor artifactPfd,
        in byte[] eventJsonUtf8,
        long memoryBytes,
        long stackBytes,
        long timeoutMillis,
        IPluginHostCallback callback
    );
}
