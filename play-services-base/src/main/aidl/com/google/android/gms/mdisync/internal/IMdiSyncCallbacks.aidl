package com.google.android.gms.mdisync.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.mdisync.SyncResult;

interface IMdiSyncCallbacks {
    oneway void onSyncComplete(in Status status, in SyncResult result) = 0;
}
