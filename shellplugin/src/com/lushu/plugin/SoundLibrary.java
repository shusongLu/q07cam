package com.lushu.plugin;

import java.io.*;
import java.nio.*;
import java.util.*;

final class SoundLibrary {
    static final int LIMIT = 8 * 1024 * 1024;

    static String describe(File file) throws IOException {
        long size = file.length();
        if (size < 44 || size >= LIMIT) throw new IOException("文件应小于 8 MiB 且包含完整 WAV 头");
        byte[] data = new byte[(int)size];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(data);
        }
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt()!=0x46464952 || b.getInt()!=size-8 || b.getInt()!=0x45564157)
            throw new IOException("RIFF/WAVE 文件不完整");
        int rate=0, channels=0, bytes=0;
        while (b.remaining()>=8) {
            int tag=b.getInt(), n=b.getInt();
            if (n<0 || n>b.remaining()) throw new IOException("数据块损坏");
            int end=b.position()+n;
            if (tag==0x20746d66) {
                if(n<16 || b.getShort()!=1) throw new IOException("需要 PCM WAV");
                channels=b.getShort();
                rate=b.getInt();
                if(channels<1 || channels>2 || rate<8000 || rate>96000 ||
                   b.getInt()!=rate*channels*2 || b.getShort()!=channels*2 || b.getShort()!=16)
                    throw new IOException("需要 16 位单声道或双声道 PCM，8–96 kHz");
            } else if(tag==0x61746164) bytes=n;
            b.position(end);
            if ((n&1)!=0 && b.hasRemaining()) b.get();
        }
        if(rate==0 || bytes==0 || bytes%(channels*2)!=0 || b.hasRemaining())
            throw new IOException("缺少完整音频数据");
        return String.format(Locale.ROOT,"%.2f 秒 · %d Hz · %s",bytes/(2.0*rate*channels),rate,channels==1?"单声道":"双声道");
    }

    static Map<File,String> scan(File folder) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("无法创建导入目录");
        File[] all=folder.listFiles();
        if(all==null) throw new IOException("无法读取导入目录");
        Arrays.sort(all);
        Map<File,String> result=new LinkedHashMap<>();
        for(File f:all){
            if(!f.getName().toLowerCase(Locale.ROOT).endsWith(".wav") || !f.isFile()
                    || !folder.getCanonicalFile().equals(f.getCanonicalFile().getParentFile())) continue;
            try { result.put(f,describe(f)); }
            catch(IOException e){ result.put(f,"不可用 · "+e.getMessage()); }
        }
        return result;
    }
}
