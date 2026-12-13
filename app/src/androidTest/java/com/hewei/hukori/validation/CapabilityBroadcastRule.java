package com.hewei.hukori.validation;

import static com.hewei.hukori.validation.CapabilityStoreWire.*;

/** The actual on-device fixture payload, also executable by the host wire regression. */
final class CapabilityBroadcastRule {
    static byte[] encode(String prefix, String id, boolean enabled, String... specs) {
        byte[] node = new Writer().text(1, id + ".marker").number(2, 0).number(4, 1)
            .number(6, 5000).text(10, "capBroadcast").text(14, "text.process")
            .text(15, "{\"text\":\"{broadcastMode}\"}").build();
        byte[] card = new Writer().text(1, id).text(2, id).text(3, prefix)
            .number(10, enabled ? 1 : 0).number(11, 0).text(12, prefix)
            .text(13, "system.broadcast").number(14, 1).build();
        Writer result = new Writer().number(1, 2).bytes(2, card).bytes(8, node).number(10, 1).number(11, 1);
        for (int i = 0; i < specs.length; i++) result.bytes(9, new Writer().text(1, id + ".t" + i)
            .number(2, 1).text(3, specs[i]).build());
        return result.build();
    }
}
