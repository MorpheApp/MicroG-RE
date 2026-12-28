/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.auth.aang;

import android.os.Parcel;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class AccountData extends AbstractSafeParcelable {

    @Field(1)
    public final boolean hasTransientError;

    @Field(2)
    public final boolean isSignedOut;

    @Constructor
    public AccountData(@Param(1) boolean hasTransientError, @Param(2) boolean isSignedOut) {
        this.hasTransientError = hasTransientError;
        this.isSignedOut = isSignedOut;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AccountData> CREATOR = findCreator(AccountData.class);
}
