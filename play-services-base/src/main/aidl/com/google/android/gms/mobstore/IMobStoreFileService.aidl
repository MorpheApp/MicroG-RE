package com.google.android.gms.mobstore;

import com.google.android.gms.mobstore.DeleteFileRequest;
import com.google.android.gms.mobstore.IMobStoreFileCallbacks;
import com.google.android.gms.mobstore.OpenFileDescriptorRequest;
import com.google.android.gms.mobstore.RenameRequest;

interface IMobStoreFileService {
    void openFileDescriptor(IMobStoreFileCallbacks callbacks, in OpenFileDescriptorRequest request) = 0;
    void deleteFile(IMobStoreFileCallbacks callbacks, in DeleteFileRequest request) = 1;
    void rename(IMobStoreFileCallbacks callbacks, in RenameRequest request) = 2;
}
