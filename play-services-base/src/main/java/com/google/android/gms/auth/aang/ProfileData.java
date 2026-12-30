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
public class ProfileData extends AbstractSafeParcelable {

    @Field(1)
    public final String title;

    @Field(3)
    public final String dismissButtonLabel;

    @Field(4)
    public final String reserved1;

    @Field(5)
    public final String reserved2;

    @Field(6)
    public final byte[] richBodyTextHtmlProtoBytes;

    @Constructor
    public ProfileData(
            @Param(1) String title,
            @Param(3) String dismissButtonLabel,
            @Param(4) String reserved1,
            @Param(5) String reserved2,
            @Param(6) byte[] richBodyTextHtmlProtoBytes
    ) {
        this.title = title;
        this.dismissButtonLabel = dismissButtonLabel;
        this.reserved1 = reserved1;
        this.reserved2 = reserved2;
        this.richBodyTextHtmlProtoBytes = richBodyTextHtmlProtoBytes;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<ProfileData> CREATOR = findCreator(ProfileData.class);
}
