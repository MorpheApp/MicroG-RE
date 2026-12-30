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
public class GoogleAccount extends AbstractSafeParcelable {

    @Field(1)
    public final String id;

    @Field(2)
    public final String type;

    @Field(3)
    public final String name;

    @Constructor
    public GoogleAccount(@Param(1) String id, @Param(2) String type, @Param(3) String name) {
        this.id = id;
        this.type = type;
        this.name = name;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GoogleAccount> CREATOR = findCreator(GoogleAccount.class);
}
