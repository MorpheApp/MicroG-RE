/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.auth.aang;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class SyncAccountStateResponse extends AbstractSafeParcelable {

    @Field(1)
    public final AccountData accountData;

    @Field(2)
    @Nullable
    public final ProfileData profileData;

    @Constructor
    public SyncAccountStateResponse(
            @Param(1) AccountData accountData,
            @Param(2) @Nullable ProfileData profileData
    ) {
        this.accountData = accountData;
        this.profileData = profileData;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SyncAccountStateResponse> CREATOR = findCreator(SyncAccountStateResponse.class);
}
