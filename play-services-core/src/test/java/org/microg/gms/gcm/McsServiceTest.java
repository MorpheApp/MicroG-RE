/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.gcm;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.TransportInfo;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;

import java.lang.reflect.Constructor;

import static android.net.ConnectivityManager.TYPE_ETHERNET;
import static android.net.ConnectivityManager.TYPE_MOBILE;
import static android.net.ConnectivityManager.TYPE_VPN;
import static android.net.ConnectivityManager.TYPE_WIFI;
import static android.net.NetworkCapabilities.NET_CAPABILITY_FOREGROUND;
import static android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET;
import static android.net.NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED;
import static android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED;
import static android.net.NetworkCapabilities.TRANSPORT_CELLULAR;
import static android.net.NetworkCapabilities.TRANSPORT_ETHERNET;
import static android.net.NetworkCapabilities.TRANSPORT_VPN;
import static android.net.NetworkCapabilities.TRANSPORT_WIFI;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class McsServiceTest {
    private static final int DISABLED = -1;
    private static final int AUTOMATIC = 0;

    private ConnectivityManager manager;
    private ShadowConnectivityManager shadowManager;

    @Before
    public void setUp() {
        manager = (ConnectivityManager) RuntimeEnvironment.getApplication()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        shadowManager = Shadow.extract(manager);
        shadowManager.clearAllNetworks();
    }

    @Test
    public void prefersWifi() throws Exception {
        addNetwork(TYPE_MOBILE, TRANSPORT_CELLULAR);
        Network wifi = addNetwork(TYPE_WIFI, TRANSPORT_WIFI);
        setActive(addVpn(true));

        assertEquals(wifi, getBypassNetwork(AUTOMATIC));
    }

    @Test
    public void nonBypassableVpnIsNotBypassed() throws Exception {
        addNetwork(TYPE_WIFI, TRANSPORT_WIFI);
        setActive(addVpn(false));

        assertNull(getBypassNetwork(AUTOMATIC));
    }

    @Test
    public void vpnThatIsNotUsedByThisAppIsIgnored() throws Exception {
        setActive(addNetwork(TYPE_WIFI, TRANSPORT_WIFI));
        addVpn(true);

        assertNull(getBypassNetwork(AUTOMATIC));
    }

    @Test
    public void unusableNetworksAreSkipped() throws Exception {
        Network mobile = addNetwork(TYPE_MOBILE, TRANSPORT_CELLULAR);
        Network wifi = addNetwork(TYPE_WIFI, TRANSPORT_WIFI);
        Network ethernet = addNetwork(TYPE_ETHERNET, TRANSPORT_ETHERNET);
        setActive(addVpn(true));

        removeCapability(wifi, NET_CAPABILITY_VALIDATED);
        removeCapability(mobile, NET_CAPABILITY_FOREGROUND);
        assertEquals(ethernet, getBypassNetwork(AUTOMATIC));

        removeCapability(ethernet, NET_CAPABILITY_NOT_RESTRICTED);
        assertNull(getBypassNetwork(AUTOMATIC));
    }

    @Test
    public void networkDisabledInSettingsIsNotUsed() throws Exception {
        Network mobile = addNetwork(TYPE_MOBILE, TRANSPORT_CELLULAR);
        setActive(addVpn(true));

        assertEquals(mobile, getBypassNetwork(AUTOMATIC));
        assertNull(getBypassNetwork(DISABLED));
    }

    private Network getBypassNetwork(int networkMobile) {
        int interval = 300000;
        GcmPrefs prefs = new GcmPrefs(false, null, false, true, networkMobile,
                AUTOMATIC, AUTOMATIC, AUTOMATIC, interval, interval, interval);
        return McsService.getBypassNetwork(manager, prefs);
    }

    /**
     * Uses the network type as the network id, because the shadow finds the active network that way.
     */
    private Network addNetwork(int type, int transport) {
        Network network = ShadowNetwork.newInstance(type);
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        ShadowNetworkCapabilities shadowCapabilities = Shadow.extract(capabilities);
        shadowCapabilities.addTransportType(transport);
        shadowCapabilities.addCapability(NET_CAPABILITY_INTERNET);
        shadowCapabilities.addCapability(NET_CAPABILITY_VALIDATED);
        shadowCapabilities.addCapability(NET_CAPABILITY_NOT_RESTRICTED);
        shadowCapabilities.addCapability(NET_CAPABILITY_FOREGROUND);
        shadowManager.addNetwork(network, ShadowNetworkInfo.newInstance(
                NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED));
        shadowManager.setNetworkCapabilities(network, capabilities);
        return network;
    }

    private Network addVpn(boolean bypassable) throws Exception {
        Network network = addNetwork(TYPE_VPN, TRANSPORT_VPN);
        Constructor<?> constructor = Class.forName("android.net.VpnTransportInfo").getDeclaredConstructor(
                int.class, String.class, boolean.class, boolean.class);
        constructor.setAccessible(true);
        ShadowNetworkCapabilities shadowCapabilities = Shadow.extract(manager.getNetworkCapabilities(network));
        shadowCapabilities.setTransportInfo((TransportInfo) constructor.newInstance(1, "test", bypassable, false));
        return network;
    }

    private void setActive(Network network) {
        shadowManager.setActiveNetworkInfo(manager.getNetworkInfo(network));
    }

    private void removeCapability(Network network, int capability) {
        ShadowNetworkCapabilities shadowCapabilities = Shadow.extract(manager.getNetworkCapabilities(network));
        shadowCapabilities.removeCapability(capability);
    }
}
