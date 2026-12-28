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
public class OpenFileDescriptorRequest extends AbstractSafeParcelable {

    public static final int MODE_READ = 0;
    public static final int MODE_WRITE = 1;

    @Field(1)
    @Nullable
    public final Uri uri;
    @Field(2)
    public final int mode;

    @Constructor
    public OpenFileDescriptorRequest(@Param(1) @Nullable Uri uri, @Param(2) int mode) {
        this.uri = uri;
        this.mode = mode;
    }

    @NonNull
    @Override
    public String toString() {
        return ToStringHelper.name("OpenFileDescriptorRequest")
                .field("uri", uri)
                .field("mode", mode)
                .end();
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<OpenFileDescriptorRequest> CREATOR = findCreator(OpenFileDescriptorRequest.class);
}
