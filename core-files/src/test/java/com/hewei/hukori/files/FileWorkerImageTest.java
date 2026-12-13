package com.hewei.hukori.files;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static org.junit.Assert.*;

public class FileWorkerImageTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();
    private File zip(byte[] bytes,String abi) throws IOException {
        File apk=folder.newFile();
        try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(apk))){
            ZipEntry entry=new ZipEntry("assets/hukori-files/"+abi+"/worker");
            entry.setMethod(ZipEntry.STORED);entry.setSize(bytes.length);CRC32 crc=new CRC32();crc.update(bytes);entry.setCrc(crc.getValue());
            out.putNextEntry(entry);out.write(bytes);out.closeEntry();
        }return apk;
    }
    private byte[] image() throws IOException {return Files.readAllBytes(Path.of(System.getProperty("hukori.files.worker")));}
    @Test public void capturedGenerationSurvivesRemovedApkAndWritesIdenticalExecutable() throws Exception {
        byte[] original=image();File apk=zip(original,"x86_64");
        FileWorkerImage captured=FileWorkerImage.capture(apk,new String[]{"unknown","x86_64"});
        Files.delete(apk.toPath());File destination=folder.newFile();captured.write(destination);
        assertArrayEquals(original,Files.readAllBytes(destination.toPath()));assertEquals(64,captured.sha256.length());
        assertEquals("x86_64",captured.abi);assertEquals(original.length,captured.size());
    }
    @Test public void invalidAbiTruncationHeaderAndBudgetAreRejected() throws Exception {
        byte[] nativeImage=image();
        assertThrows(IOException.class,()->FileWorkerImage.capture(zip(nativeImage,"arm64-v8a"),new String[]{"arm64-v8a"}));
        assertThrows(IOException.class,()->FileWorkerImage.capture(zip(Arrays.copyOf(nativeImage,20),"x86_64"),new String[]{"x86_64"}));
        byte[] bad=nativeImage.clone();bad[52]=0;bad[53]=0;
        assertThrows(IOException.class,()->FileWorkerImage.capture(zip(bad,"x86_64"),new String[]{"x86_64"}));
        assertThrows(IOException.class,()->FileWorkerImage.capture(zip(new byte[FileWorkerImage.MAX_BYTES+1],"x86_64"),new String[]{"x86_64"}));
        assertThrows(IOException.class,()->FileWorkerImage.capture(zip(nativeImage,"x86_64"),new String[]{"x86"}));
    }
    @Test public void zipCrcMismatchIsRejectedEvenIfElfLooksCorrect() throws Exception {
        byte[] nativeImage=image();File apk=zip(nativeImage,"x86_64");byte[] encoded=Files.readAllBytes(apk.toPath());
        int name=(encoded[26]&255)|((encoded[27]&255)<<8),extra=(encoded[28]&255)|((encoded[29]&255)<<8);
        encoded[30+name+extra+nativeImage.length-1]^=1;Files.write(apk.toPath(),encoded);
        assertThrows(IOException.class,()->FileWorkerImage.capture(apk,new String[]{"x86_64"}));
    }
}
