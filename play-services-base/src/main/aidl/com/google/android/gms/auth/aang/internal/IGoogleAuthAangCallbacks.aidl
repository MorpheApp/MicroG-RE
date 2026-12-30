package com.google.android.gms.auth.aang.internal;

import com.google.android.gms.auth.aang.ErrorDetails;
import com.google.android.gms.auth.aang.FetchAccountsResult;
import com.google.android.gms.auth.aang.GetTokenResponse;
import com.google.android.gms.auth.aang.SyncAccountStateResponse;
import com.google.android.gms.common.api.Status;

interface IGoogleAuthAangCallbacks {
    oneway void onFetchAccountsComplete(in Status status, in FetchAccountsResult result) = 0;
    oneway void onGetTokenComplete(in Status status, in GetTokenResponse response) = 1;
    oneway void onHasCapabilitiesComplete(in Status status, int result) = 2;
    oneway void onSyncAccountStateComplete(in Status status, in SyncAccountStateResponse response) = 3;
    oneway void onGetTokenWithErrorDetailsComplete(in Status status, in GetTokenResponse response, in ErrorDetails errorDetails) = 5;
}
