package com.hewei.hukori.sql;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class SqlRowsTest {
  // Native block layout fixture: width=5 rows=1, NULL, Long.MIN, -0.0, NUL text, raw BLOB.
  private byte[] fixture() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    out.writeInt(SqlRows.MAGIC); out.writeLong(42); out.writeByte(0);
    out.writeInt(5); out.writeInt(1); out.writeByte(0);
    out.writeByte(1); out.writeLong(Long.MIN_VALUE);
    out.writeByte(2); out.writeLong(0x8000000000000000L);
    out.writeByte(3); out.writeInt(3); out.write(new byte[]{65,0,66});
    out.writeByte(4); out.writeInt(3); out.write(new byte[]{-1,0,1});
    return bytes.toByteArray();
  }
  private SqlRows.Reply read(byte[] frame) throws IOException {
    return SqlRows.read(new DataInputStream(new ByteArrayInputStream(frame)), frame.length);
  }
  @Test public void preservesExactSqlTypes() throws Exception {
    SqlRows.Reply reply = read(fixture()); assertEquals(42,reply.id);
    List<?> row = (List<?>)((List<?>)reply.value).get(0);
    assertNull(row.get(0)); assertEquals(Long.MIN_VALUE,row.get(1));
    assertEquals(0x8000000000000000L,Double.doubleToRawLongBits((Double)row.get(2)));
    assertEquals("A\0B",row.get(3)); assertArrayEquals(new byte[]{-1,0,1},(byte[])row.get(4));
  }
  @Test public void rejectsEveryTruncationAndTrailingBytes() throws Exception {
    byte[] good=fixture();
    for(int size=0;size<good.length;size++) fails(Arrays.copyOf(good,size));
    fails(Arrays.copyOf(good,good.length+1));
  }
  @Test public void rejectsInvalidDimensionsAndTagsBeforeLargeAllocations() throws Exception {
    byte[] f=fixture(); ByteBuffer.wrap(f).putInt(13,Integer.MAX_VALUE);fails(f);
    f=fixture();ByteBuffer.wrap(f).putInt(17,-1);fails(f);
    f=fixture();f[21]=7;fails(f);
    f=fixture();ByteBuffer.wrap(f).putInt(41,Integer.MAX_VALUE);fails(f);
    try {SqlRows.read(new DataInputStream(new ByteArrayInputStream(new byte[0])),Integer.MAX_VALUE);fail();}catch(IOException expected){}
  }
  @Test public void senderClearsSensitiveBodyAndMetadataRoundTrips() throws Exception {
    byte[] fixture=fixture(),body=Arrays.copyOfRange(fixture,13,fixture.length);
    ByteArrayOutputStream wire=new ByteArrayOutputStream();
    new SqlRows(new String[]{"a","a","real","text","blob"},body).write(new DataOutputStream(wire),9);
    assertArrayEquals(new byte[body.length],body);
    DataInputStream input=new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
    SqlRows.Reply reply=SqlRows.read(input,-input.readInt());
    assertEquals(9,reply.id);assertEquals(Arrays.asList("a","a","real","text","blob"),((Map<?,?>)reply.value).get("columns"));
  }
  @Test public void rejectsBadUtf8AndNonFiniteReal() throws Exception {
    byte[] frame=fixture();frame[45]=(byte)0xff;fails(frame);
    frame=fixture();ByteBuffer.wrap(frame).putLong(32,0x7ff0000000000000L);fails(frame);
  }
  private void fails(byte[] frame) throws Exception {try {read(frame);fail("Accepted malformed frame");}catch(IOException expected){}}
}
