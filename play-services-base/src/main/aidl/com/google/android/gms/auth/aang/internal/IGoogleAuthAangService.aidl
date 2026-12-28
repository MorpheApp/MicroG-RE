package com.google.android.gms.auth.aang.internal;

import com.google.android.gms.auth.aang.FetchAccountsRequest;
import com.google.android.gms.auth.aang.GetTokenRequest;
import com.google.android.gms.auth.aang.HasCapabilitiesRequest;
import com.google.android.gms.auth.aang.SyncAccountStateRequest;
import com.google.android.gms.auth.aang.internal.IGoogleAuthAangCallbacks;
import com.google.android.gms.common.api.internal.IStatusCallback;

interface IGoogleAuthAangService {
    void fetchAccounts(IGoogleAuthAangCallbacks callbacks, in FetchAccountsRequest request) = 0;
    void getToken(IGoogleAuthAangCallbacks callbacks, in GetTokenRequest request) = 1;
    void clearToken(IStatusCallback callback, String token) = 2;
    void hasCapabilities(IGoogleAuthAangCallbacks callbacks, in HasCapabilitiesRequest request) = 3;
    void syncAccountState(IGoogleAuthAangCallbacks callbacks, in SyncAccountStateRequest request) = 4;
}
