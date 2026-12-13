package com.hewei.hukori.hook;

import org.junit.Test;
import static org.junit.Assert.*;

public class SensorPrivacyCallsTest {
    public static class Modern {
        boolean all; int writes, wrongReads, user, source, sensor; boolean enabled;
        public boolean isSensorPrivacyEnabled() { return all; }
        public void setSensorPrivacy(boolean enabled) { all = enabled; }
        public boolean isToggleSensorPrivacyEnabled(int type, int sensor) { wrongReads++; return false; }
        public void setToggleSensorPrivacy(int user, int source, int sensor, boolean enabled) { writes++; this.user=user; this.source=source; this.sensor=sensor; this.enabled=enabled; }
    }
    public static class Local {
        int user, sensor;
        public boolean isSensorPrivacyEnabled(int user, int sensor) { this.user=user;this.sensor=sensor;return user==10; }
    }
    public static class Legacy {
        int user, source, sensor;
        public boolean isIndividualSensorPrivacyEnabled(int user, int sensor) { this.user=user;this.sensor=sensor;return sensor==2; }
        public void setIndividualSensorPrivacy(int user,int source,int sensor,boolean enabled) { this.user=user;this.source=source;this.sensor=sensor; }
    }
    public static class Reject extends Modern {
        int retries;
        @Override public void setToggleSensorPrivacy(int u,int s,int n,boolean b) { writes++;throw new SecurityException("rejected"); }
        public void setIndividualSensorPrivacy(int u,int s,int n,boolean b) { retries++; }
    }
    @Test public void modernReadsRequestedUserThroughLocalService() throws Throwable {
        Modern api=new Modern();Local local=new Local();SensorPrivacyCalls calls=new SensorPrivacyCalls(api,Modern.class,local,Local.class);
        assertTrue(calls.read(10,2));assertEquals(10,local.user);assertEquals(0,api.wrongReads);
        calls.write(10,5,2,true);assertEquals(10,api.user);assertEquals(5,api.source);assertEquals(2,api.sensor);assertTrue(api.enabled);
        calls.writeAll(true);assertTrue(calls.readAll());
    }
    @Test public void legacyReadsAndWritesHaveTheSameExplicitUser() throws Throwable {
        Legacy api=new Legacy();SensorPrivacyCalls calls=new SensorPrivacyCalls(api,Legacy.class,null,null);
        assertTrue(calls.read(12,2));assertEquals(12,api.user);calls.write(15,4,1,false);assertEquals(15,api.user);assertEquals(1,api.sensor);
    }
    @Test public void absentPerUserReaderNeverUsesCurrentUserReader() throws Throwable {
        Modern api=new Modern();SensorPrivacyCalls calls=new SensorPrivacyCalls(api,Modern.class,null,null);
        try { calls.read(10,1);fail(); } catch(NoSuchMethodException expected) {} assertEquals(0,api.wrongReads);
    }
    @Test public void setterExceptionDoesNotTryLegacySetter() throws Throwable {
        Reject api=new Reject();SensorPrivacyCalls calls=new SensorPrivacyCalls(api,Reject.class,new Local(),Local.class);
        try { calls.write(10,5,1,true);fail(); } catch(SecurityException expected) {}
        assertEquals(1,api.writes);assertEquals(0,api.retries);
    }
}
