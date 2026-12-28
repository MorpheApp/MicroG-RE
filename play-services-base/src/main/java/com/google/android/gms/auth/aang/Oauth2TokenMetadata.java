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

import java.util.List;

@Hide
@SafeParcelable.Class
public class Oauth2TokenMetadata extends AbstractSafeParcelable {

    @Field(1)
    @Nullable
    public final Long expirationTimeSecs;

    @Field(2)
    public final List<String> grantedScopes;

    @Constructor
    public Oauth2TokenMetadata(
            @Param(1) @Nullable Long expirationTimeSecs,
            @Param(2) List<String> grantedScopes
    ) {
        this.expirationTimeSecs = expirationTimeSecs;
        this.grantedScopes = grantedScopes;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<Oauth2TokenMetadata> CREATOR = findCreator(Oauth2TokenMetadata.class);
}
