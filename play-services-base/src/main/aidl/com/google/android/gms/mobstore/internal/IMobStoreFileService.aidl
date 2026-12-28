package com.google.android.gms.mobstore.internal;

import android.net.Uri;
import com.google.android.gms.mobstore.internal.IMobStoreFileCallbacks;

interface IMobStoreFileService {
    void openFileDescriptor(IMobStoreFileCallbacks callbacks, in Uri uri, int mode) = 0;
    void deleteFile(IMobStoreFileCallbacks callbacks, in Uri uri) = 1;
    void rename(IMobStoreFileCallbacks callbacks, in Uri fromUri, in Uri toUri) = 2;
}
