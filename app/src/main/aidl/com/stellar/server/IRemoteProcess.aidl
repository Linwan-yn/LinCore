package com.stellar.server;

// 同 moe.shizuku.server.IRemoteProcess：必须走 AIDL 隐式顺序 1..8。
// 写 `method() = N` 会让事务号变成 FIRST_CALL_TRANSACTION + N（整体 +1），
// 接口错位一位，客户端取流拿到 null PFD。详见 moe 那份的注释。
interface IRemoteProcess {

    ParcelFileDescriptor getOutputStream();

    ParcelFileDescriptor getInputStream();

    ParcelFileDescriptor getErrorStream();

    int waitFor();

    int exitValue();

    void destroy();

    boolean alive();

    boolean waitForTimeout(long timeout, String unit);
}
