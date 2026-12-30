/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mobstore;

import android.net.Uri;
import android.os.Parcel;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;
import org.microg.gms.utils.ToStringHelper;

@Hide
@SafeParcelable.Class
public class RenameRequest extends AbstractSafeParcelable {

    @Field(1)
    @Nullable
    public final Uri from;
    @Field(2)
    @Nullable
    public final Uri to;

    @Constructor
    public RenameRequest(@Param(1) @Nullable Uri from, @Param(2) @Nullable Uri to) {
        this.from = from;
        this.to = to;
    }

    @NonNull
    @Override
    public String toString() {
        return ToStringHelper.name("RenameRequest")
                .field("from", from)
                .field("to", to)
                .end();
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<RenameRequest> CREATOR = findCreator(RenameRequest.class);
}
