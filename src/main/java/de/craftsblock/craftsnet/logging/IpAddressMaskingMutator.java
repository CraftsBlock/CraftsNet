package de.craftsblock.craftsnet.logging;

import de.craftsblock.craftsnet.CraftsNet;
import de.craftsblock.logging.mutate.LogLineMutator;

import java.util.regex.Pattern;

/**
 * Masks IPv4 and IPv6 addresses in log messages.
 */
public final class IpAddressMaskingMutator implements LogLineMutator {

    private static final Pattern IPV4 = Pattern.compile(
            "(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])"
    );

    private static final Pattern IPV6 = Pattern.compile(
            "(?i)(?<![0-9a-f])(?:[0-9a-f]{1,4}:){2,7}[0-9a-f]{0,4}(?![0-9a-f])"
    );

    @Override
    public String mutate(String line) {
        if (!CraftsNet.getInstance().getBuilder().logging().hideIps()) {
            return line;
        }

        String ipv4 = IPV4.matcher(line).replaceAll("[IP]");
        return IPV6.matcher(ipv4).replaceAll("[IP]");
    }
}