/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.auth.aang;

import android.net.Network;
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
public class GetTokenRequest extends AbstractSafeParcelable {

    @Field(1)
    public final GoogleAccount account;

    @Field(2)
    public final String delegationType;

    @Field(3)
    @Nullable
    public final List<String> oauth2Scopes;

    @Field(4)
    @Nullable
    public final List<String> webLoginUrls;

    @Field(5)
    @Nullable
    public final List<String> clientLoginScopes;

    @Field(6)
    @Nullable
    public final List<String> oauth2TokenIdScopes;

    @Field(7)
    @Nullable
    public final String delegateeUserId;

    @Field(8)
    public final int delegationTypeCode;

    @Field(9)
    @Nullable
    public final String callingPackage;

    @Field(10)
    public final boolean handleNotification;

    @Field(11)
    @Nullable
    public final byte[] appRestrictionInfo;

    @Field(12)
    @Nullable
    public final Network network;

    @Field(13)
    public final boolean useDefaultAccount;

    @Constructor
    public GetTokenRequest(
            @Param(1) GoogleAccount account,
            @Param(2) String delegationType,
            @Param(3) @Nullable List<String> oauth2Scopes,
            @Param(4) @Nullable List<String> webLoginUrls,
            @Param(5) @Nullable List<String> clientLoginScopes,
            @Param(6) @Nullable List<String> oauth2TokenIdScopes,
            @Param(7) @Nullable String delegateeUserId,
            @Param(8) int delegationTypeCode,
            @Param(9) @Nullable String callingPackage,
            @Param(10) boolean handleNotification,
            @Param(11) @Nullable byte[] appRestrictionInfo,
            @Param(12) @Nullable Network network,
            @Param(13) boolean useDefaultAccount
    ) {
        this.account = account;
        this.delegationType = delegationType;
        this.oauth2Scopes = oauth2Scopes;
        this.webLoginUrls = webLoginUrls;
        this.clientLoginScopes = clientLoginScopes;
        this.oauth2TokenIdScopes = oauth2TokenIdScopes;
        this.delegateeUserId = delegateeUserId;
        this.delegationTypeCode = delegationTypeCode;
        this.callingPackage = callingPackage;
        this.handleNotification = handleNotification;
        this.appRestrictionInfo = appRestrictionInfo;
        this.network = network;
        this.useDefaultAccount = useDefaultAccount;
    }

    @Override
    public void writeToParcel(@NonNull Parcel dest, int flags) {
        CREATOR.writeToParcel(this, dest, flags);
    }

    public static final SafeParcelableCreatorAndWriter<GetTokenRequest> CREATOR = findCreator(GetTokenRequest.class);
}
