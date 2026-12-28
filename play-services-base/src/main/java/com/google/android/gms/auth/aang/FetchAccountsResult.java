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
public class FetchAccountsResult extends AbstractSafeParcelable {

    @Field(1)
    public final List<GoogleAccount> accounts;

    @Field(2)
    @Nullable
    public final List<AccountWithData> accountsWithData;

    @Constructor
    public FetchAccountsResult(
            @Param(1) List<GoogleAccount> accounts,
            @Param(2) @Nullable List<AccountWithData> accountsWithData
    ) {
        this.accounts = accounts;
        this.accountsWithData = accountsWithData;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<FetchAccountsResult> CREATOR = findCreator(FetchAccountsResult.class);
}
