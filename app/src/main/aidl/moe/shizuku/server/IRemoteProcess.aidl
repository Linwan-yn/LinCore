package moe.shizuku.server;

// 事务码必须走 AIDL 隐式顺序 1..8，与第三方 Shizuku 客户端（moe.shizuku.server.IRemoteProcess）对齐。
//
// 严禁写 `method() = N` 这种显式赋值：AIDL 会把 N 当成 0-based 索引，
// 生成的事务号变成 FIRST_CALL_TRANSACTION + N，也就是整体 +1，整份接口错位一位。
// 症状极隐蔽：
//   客户端 code=1(getOutputStream) → 服务端不认，reply 一个字节都没写
//   → 客户端 readTypedObject 读出 null PFD
//   → AutoCloseOutputStream.<init> 在 ParcelFileDescriptor.getFileDescriptor() 上空 NPE
//   → 表现和「Shizuku 没连上」几乎一样，实际连接完全正常。
//
// 1.1.9.3-fix17 实测坐实（AppOpsNext 安装 native daemon）：
//   onTransact 未识别的事务码: code=1
//   onTransact 抛异常: code=6  →  LinRemoteProcessAdapter.exitValue   （应为 5）
//   onTransact 未识别的事务码: code=1
//   getOutputStream: ok, fd=89   （客户端实际发的是 2=getInputStream）
//   getInputStream:  ok, fd=86   （客户端实际发的是 3=getErrorStream）
// fix18 删掉全部 `= N`，恢复隐式编号。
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
