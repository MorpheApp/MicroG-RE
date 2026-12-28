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
public class AccountWithData extends AbstractSafeParcelable {

    @Field(1)
    public final GoogleAccount account;

    @Field(2)
    public final AccountData accountData;

    @Constructor
    public AccountWithData(@Param(1) GoogleAccount account, @Param(2) AccountData accountData) {
        this.account = account;
        this.accountData = accountData;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<AccountWithData> CREATOR = findCreator(AccountWithData.class);
}
