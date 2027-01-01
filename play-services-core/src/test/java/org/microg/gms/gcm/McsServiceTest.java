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

import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TransportInfo;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class McsServiceTest {
    private McsService service;
    private ShadowConnectivityManager connectivityManager;

    @Before
    public void setUp() {
        service = Robolectric.buildService(McsService.class).get();
        ConnectivityManager manager = (ConnectivityManager) service.getSystemService(
                android.content.Context.CONNECTIVITY_SERVICE);
        connectivityManager = Shadow.extract(manager);
        connectivityManager.clearAllNetworks();
    }

    @Test
    public void bypassableVpnWithoutUnderlyingNetworksUsesWifi() throws Exception {
        addNetwork(1, NetworkCapabilities.TRANSPORT_CELLULAR, false, false);
        Network wifi = addNetwork(2, NetworkCapabilities.TRANSPORT_WIFI, false, false);
        addNetwork(3, NetworkCapabilities.TRANSPORT_VPN, true, true);

        assertEquals(wifi, getBypassNetwork());
    }

    @Test
    public void nonBypassableVpnDoesNotBypass() throws Exception {
        addNetwork(1, NetworkCapabilities.TRANSPORT_WIFI, false, false);
        addNetwork(2, NetworkCapabilities.TRANSPORT_VPN, true, false);

        assertNull(getBypassNetwork());
    }

    private Network addNetwork(int netId, int transport, boolean vpn, boolean bypassable) throws Exception {
        Network network = ShadowNetwork.newInstance(netId);
        NetworkCapabilities capabilities = ShadowNetworkCapabilities.newInstance();
        ShadowNetworkCapabilities shadowCapabilities = Shadow.extract(capabilities);
        shadowCapabilities.addTransportType(transport);
        shadowCapabilities.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        shadowCapabilities.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (vpn) {
            Class<?> vpnTransportClass = Class.forName("android.net.VpnTransportInfo");
            Constructor<?> constructor = vpnTransportClass.getDeclaredConstructor(
                    int.class, String.class, boolean.class, boolean.class);
            constructor.setAccessible(true);
            TransportInfo transportInfo = (TransportInfo) constructor.newInstance(1, "test", bypassable, false);
            shadowCapabilities.setTransportInfo(transportInfo);
        }
        connectivityManager.addNetwork(network, null);
        connectivityManager.setNetworkCapabilities(network, capabilities);
        return network;
    }

    private Network getBypassNetwork() throws Exception {
        Method method = McsService.class.getDeclaredMethod("getBypassNetwork");
        method.setAccessible(true);
        return (Network) method.invoke(service);
    }
}
