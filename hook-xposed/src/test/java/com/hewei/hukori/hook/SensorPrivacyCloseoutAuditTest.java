package com.hewei.hukori.hook;

import org.junit.Test;
import static org.junit.Assert.*;

public class SensorPrivacyCloseoutAuditTest {
    public static class ReadOnly {
        public boolean isSensorPrivacyEnabled() { return false; }
        public boolean isIndividualSensorPrivacyEnabled(int user, int sensor) { return user == 10 && sensor == 2; }
    }
    public static class FailingLocal {
        public boolean isSensorPrivacyEnabled(int user, int sensor) { throw new IllegalStateException("reader failed"); }
    }
    public static class LegacyReader extends ReadOnly {
        int reads;
        @Override public boolean isIndividualSensorPrivacyEnabled(int user, int sensor) { reads++; return false; }
    }
    public static class WrongLocal {
        public int isSensorPrivacyEnabled(int user, int sensor) { return 0; }
    }
    public static class WrongReader {
        public int isIndividualSensorPrivacyEnabled(int user, int sensor) { return 0; }
    }
    @Test public void readOnlyContractsWorkWithoutSetters() throws Throwable {
        ReadOnly api = new ReadOnly(); SensorPrivacyCalls calls = new SensorPrivacyCalls(api, ReadOnly.class, null, null);
        assertFalse(calls.readAll()); assertTrue(calls.read(10, 2)); assertFalse(calls.read(0, 2));
        assertThrows(NoSuchMethodException.class, () -> calls.prepare(true, true));
        assertThrows(NoSuchMethodException.class, () -> calls.prepare(false, true));
        assertTrue(calls.read(10, 2));
    }
    @Test public void failureAfterReaderInvocationDoesNotChangeSource() throws Throwable {
        LegacyReader api = new LegacyReader(); SensorPrivacyCalls calls = new SensorPrivacyCalls(api, LegacyReader.class, new FailingLocal(), FailingLocal.class);
        assertThrows(IllegalStateException.class, () -> calls.read(10, 2)); assertEquals(0, api.reads);
    }
    @Test public void wrongReturnTypeIsRejectedBeforeCallingAndCanSelectVerifiedLegacyReader() throws Throwable {
        ReadOnly api = new ReadOnly(); SensorPrivacyCalls compatible = new SensorPrivacyCalls(api, ReadOnly.class, new WrongLocal(), WrongLocal.class);
        assertTrue(compatible.read(10, 2));
        SensorPrivacyCalls absent = new SensorPrivacyCalls(new WrongReader(), WrongReader.class, null, null);
        assertThrows(NoSuchMethodException.class, () -> absent.read(10, 2));
    }
}
