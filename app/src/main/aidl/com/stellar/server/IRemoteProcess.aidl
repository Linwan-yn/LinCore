package com.stellar.server;

// 同 moe.shizuku.server.IRemoteProcess：事务码显式固定为原隐式顺序 1..8。
interface IRemoteProcess {

    ParcelFileDescriptor getOutputStream() = 1;

    ParcelFileDescriptor getInputStream() = 2;

    ParcelFileDescriptor getErrorStream() = 3;

    int waitFor() = 4;

    int exitValue() = 5;

    void destroy() = 6;

    boolean alive() = 7;

    boolean waitForTimeout(long timeout, String unit) = 8;
}
