package com.google.android.gms.mdisync.internal;

import com.google.android.gms.mdisync.CallerInfo;
import com.google.android.gms.mdisync.SyncRequest;
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks;

interface IMdiSyncService {
    void sync(IMdiSyncCallbacks callbacks, in SyncRequest request, in CallerInfo callerInfo) = 0;
}
