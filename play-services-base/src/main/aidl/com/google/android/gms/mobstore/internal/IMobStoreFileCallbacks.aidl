package com.google.android.gms.mobstore.internal;

import com.google.android.gms.common.api.Status;
import com.google.android.gms.mobstore.OpenFileDescriptorResponse;

interface IMobStoreFileCallbacks {
    oneway void onFileDescriptorOpened(in Status status, in OpenFileDescriptorResponse response) = 0;
    oneway void onDeleted(in Status status) = 1;
    oneway void onRenamed(in Status status) = 2;
}
