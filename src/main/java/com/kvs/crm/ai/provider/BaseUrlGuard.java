package com.kvs.crm.ai.provider;

import org.springframework.stereotype.Component;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Keeps a tenant admin's base URL from reaching our own network: https only, no user info or query, and no name that resolves to
 * a loopback, private, link-local (cloud metadata) or other non-public address.
 */
@Component
public class BaseUrlGuard {

    private final boolean allowPrivate;

    public BaseUrlGuard(AiProperties props) {
        this.allowPrivate = props.allowPrivateBaseUrl();
    }

    public boolean allowed(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            return false;
        }
        if (allowPrivate) {
            return "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        }
        if (!"https".equals(uri.getScheme())) {
            return false;
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!isPublic(address)) {
                    return false;
                }
            }
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet6Address) {
            return (b[0] & 0xfe) != 0xfc; // fc00::/7, unique local
        }
        int first = b[0] & 0xff;
        int second = b[1] & 0xff;
        return first != 0 && first < 240 && !(first == 100 && second >= 64 && second < 128); // 100.64.0.0/10, carrier NAT
    }
}
