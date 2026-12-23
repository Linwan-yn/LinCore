package moe.shizuku.server;

// 事务码显式固定：本接口与第三方 Shizuku API 客户端共用，code 一旦随方法增删漂移，
// 旧客户端 / 旧服务端之间就会错位调用，表现与「Binder 不通」极像。显式编号后新增
// 方法只能追加、不能插队。当前编号与原隐式顺序 1..8 完全一致，无行为变更。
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
