/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mdisync;

import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class SyncRequest extends AbstractSafeParcelable {

    @Field(1)
    public final int operationType;

    @Field(2)
    @Nullable
    public final byte[] payload;

    @Field(3)
    @Nullable
    public final SyncOptions options;

    @Field(4)
    public final long requestTimestamp;

    @Constructor
    public SyncRequest(
            @Param(1) int operationType,
            @Param(2) @Nullable byte[] payload,
            @Param(3) @Nullable SyncOptions options,
            @Param(4) long requestTimestamp
    ) {
        this.operationType = operationType;
        this.payload = payload;
        this.options = options;
        this.requestTimestamp = requestTimestamp;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<SyncRequest> CREATOR = findCreator(SyncRequest.class);
}
