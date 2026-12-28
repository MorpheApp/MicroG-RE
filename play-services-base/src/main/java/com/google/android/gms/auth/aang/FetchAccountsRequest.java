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

import java.util.List;

@Hide
@SafeParcelable.Class
public class FetchAccountsRequest extends AbstractSafeParcelable {

    @Field(1)
    public final String accountType;

    @Field(2)
    public final List<String> filters;

    @Field(3)
    public final List<String> packages;

    @Field(4)
    public final boolean includeAccountData;

    @Constructor
    public FetchAccountsRequest(
            @Param(1) String accountType,
            @Param(2) List<String> filters,
            @Param(3) List<String> packages,
            @Param(4) boolean includeAccountData
    ) {
        this.accountType = accountType;
        this.filters = filters;
        this.packages = packages;
        this.includeAccountData = includeAccountData;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<FetchAccountsRequest> CREATOR = findCreator(FetchAccountsRequest.class);
}
