package de.craftsblock.craftsnet.logging;

import de.craftsblock.craftsnet.CraftsNet;
import de.craftsblock.logging.LogValue;
import de.craftsblock.logging.adapter.LogAdapter;

public class IpLogValue implements LogValue<String> {

    private static final String REDACTED = "[IP]";

    private final String ip;

    private IpLogValue(String ip) {
        this.ip = ip;
    }

    @Override
    public String value(LogAdapter logAdapter) {
        if (!CraftsNet.getInstance().getBuilder().logging().hideIps()) {
            return this.ip;
        }

        return REDACTED;
    }

    public static IpLogValue of(String ip) {
        return new IpLogValue(ip);
    }

}
