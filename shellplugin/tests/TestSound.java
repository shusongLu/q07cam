package com.lushu.plugin;
import java.io.*;
import java.nio.file.*;
public class TestSound {
 public static void main(String[] a) throws Exception {
  File f=new File(a[0]);
  System.out.println(SoundLibrary.describe(f));
  File dir=Files.createTempDirectory(Paths.get("work"),"wavtest").toFile();
  for(int n:new int[]{0,44,8*1024*1024}) try(RandomAccessFile out=new RandomAccessFile(new File(dir,n+".wav"),"rw")){out.setLength(n);}
  if(SoundLibrary.scan(dir).values().stream().filter(s->s.startsWith("不可用")).count()!=3) throw new AssertionError();
  System.out.println("invalid cases OK");
 }
}
