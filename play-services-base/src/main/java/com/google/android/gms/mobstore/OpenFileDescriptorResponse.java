/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.mobstore;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;

import androidx.annotation.NonNull;

import com.google.android.gms.common.internal.safeparcel.AbstractSafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelable;
import com.google.android.gms.common.internal.safeparcel.SafeParcelableCreatorAndWriter;

import org.microg.gms.common.Hide;

@Hide
@SafeParcelable.Class
public class OpenFileDescriptorResponse extends AbstractSafeParcelable {

    @Field(1)
    public final ParcelFileDescriptor fileDescriptor;

    @Constructor
    public OpenFileDescriptorResponse(@Param(1) ParcelFileDescriptor fileDescriptor) {
        this.fileDescriptor = fileDescriptor;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<OpenFileDescriptorResponse> CREATOR =
            findCreator(OpenFileDescriptorResponse.class);
}
