package moe.shizuku.server;

// 事务码显式固定为原隐式顺序 1..2，无行为变更。
interface IShizukuServiceConnection {

    oneway void connected(IBinder service) = 1;

    oneway void died() = 2;
}
