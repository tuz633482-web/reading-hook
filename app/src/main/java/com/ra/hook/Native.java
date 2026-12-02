package com.ra.hook;

/** 原生层入口（librahook.so） */
public class Native {
    public static native int ping();

    /** 安装 AAudio / AudioRecord 的录音读取 hook，返回状态字符串 */
    public static native String hooks();

    /** 读取采集统计 calls/frames */
    public static native String stats();
}
