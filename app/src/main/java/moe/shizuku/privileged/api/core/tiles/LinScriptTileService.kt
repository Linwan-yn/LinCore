package moe.shizuku.privileged.api.core.tiles

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.privileged.api.MainActivity
import moe.shizuku.privileged.api.core.ModuleStore
import moe.shizuku.privileged.api.core.ScriptItem
import moe.shizuku.privileged.api.core.Prefs
import moe.shizuku.privileged.api.core.ShizukuManager

/**
 * #266 控制中心磁贴基类：一个槽位绑定一条用户自建脚本。
 *
 * - 开关型脚本（含 #on/#off）：磁贴亮/灭显示当前态，点按**先乐观翻转**再执行命令，失败回滚。
 * - 普通脚本：磁贴常驻可点，点按执行一次全文。
 * - 未绑定 / 脚本已删除：磁贴置灰，点按回 App 引导绑定。
 *
 * 状态读取走 [ModuleStore.scriptBrief]（File 直读 + PREFS，不批量 shell），特权命令在 IO 协程执行，
 * 回主线程刷新磁贴，避免在 TileService 主线程同步阻塞特权通道导致状态不即时更新。
 * 结果反馈统一走 [TileFeedback]（总开关 [Prefs.tileFeedbackEnabled]）。
 */
abstract class LinScriptTileService : TileService() {

    /** 槽位号 1..[Prefs.TILE_SLOT_COUNT]，由子类固定。 */
    protected abstract val slot: Int

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartListening() {
        refresh()
    }

    /** 异步按当前绑定脚本刷新磁贴状态、文案；IO 取条目，回主线程落 tile。 */
    private fun refresh() {
        val id = Prefs.tileSlotScript(slot)
        if (id.isNullOrBlank()) {
            applyUnbound()
            return
        }
        scope.launch {
            val item = runCatching {
                ModuleStore.scriptBrief(this@LinScriptTileService, id)
            }.getOrNull()
            withContext(Dispatchers.Main) {
                applyBrief(item)
            }
        }
    }

    private fun applyUnbound() {
        val tile = qsTile ?: return
        tile.state = Tile.STATE_UNAVAILABLE
        tile.label = "未绑定脚本"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.subtitle = "点按到 App 绑定"
        }
        runCatching { tile.updateTile() }
    }

    private fun applyBrief(item: ScriptItem?) {
        val tile = qsTile ?: return
        if (item == null) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.label = "脚本已删除"
            runCatching { tile.updateTile() }
            return
        }
        tile.label = item.name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.subtitle = when {
                item.isToggle -> if (item.enabled) "已开启" else "已关闭"
                else -> "点按执行"
            }
        }
        tile.state = when {
            item.isToggle -> if (item.enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            else -> Tile.STATE_ACTIVE
        }
        runCatching { tile.updateTile() }
    }

    /** 开关型乐观翻转：命令下发前先把磁贴 UI 切到目标态，对齐 App 页面先改本地态的体验。 */
    private fun applyToggleUi(name: String, on: Boolean) {
        val tile = qsTile ?: return
        tile.label = name
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.subtitle = if (on) "已开启" else "已关闭"
        }
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        runCatching { tile.updateTile() }
    }

    override fun onClick() {
        val scriptId = Prefs.tileSlotScript(slot)
        if (scriptId.isNullOrBlank()) {
            openApp()
            return
        }
        scope.launch {
            val item = runCatching {
                ModuleStore.scriptBrief(this@LinScriptTileService, scriptId)
            }.getOrNull()

            if (item == null) {
                withContext(Dispatchers.Main) {
                    TileFeedback.show(this@LinScriptTileService, slot, scriptId, "脚本不存在: $scriptId")
                    refresh()
                }
                return@launch
            }

            // 服务未就绪：不下发命令，直接反馈提示，避免空转报错。
            if (!ShizukuManager.isLinServerRunning() && !ShizukuManager.isRunningCompat()) {
                withContext(Dispatchers.Main) {
                    TileFeedback.show(
                        this@LinScriptTileService, slot, item.name,
                        "服务未运行，请先在 App 内启动 LinCore"
                    )
                    refresh()
                }
                return@launch
            }

            if (item.isToggle) {
                val newOn = !item.enabled
                // 先乐观翻转磁贴，再后台执行；失败回滚状态。
                withContext(Dispatchers.Main) { applyToggleUi(item.name, newOn) }

                val out = runCatching {
                    ModuleStore.setEnabled(this@LinScriptTileService, item.id, newOn)
                    val block = ModuleStore.toggleBlock(
                        this@LinScriptTileService, item.id, newOn
                    )
                    if (block.isBlank()) {
                        "脚本缺少 #${if (newOn) "on" else "off"} 块"
                    } else {
                        ShizukuManager.runCommand(block, Prefs.execIdentity)
                    }
                }.getOrElse { "执行失败: ${it.message}" }

                val failed = !TileFeedback.judge(out).first
                if (failed) {
                    // 命令失败/块缺失：回滚开关态，避免磁贴与实际状态脱节。
                    ModuleStore.setEnabled(this@LinScriptTileService, item.id, !newOn)
                }

                withContext(Dispatchers.Main) {
                    TileFeedback.show(this@LinScriptTileService, slot, item.name, out)
                    refresh()
                }
            } else {
                val out = runCatching {
                    ModuleStore.runScriptById(this@LinScriptTileService, item.id)
                }.getOrElse { "执行失败: ${it.message}" }

                withContext(Dispatchers.Main) {
                    TileFeedback.show(this@LinScriptTileService, slot, item.name, out)
                    refresh()
                }
            }
        }
    }

    private fun openApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startActivityAndCollapse(intent)
            } else {
                startActivity(intent)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** 槽位 1..[Prefs.TILE_SLOT_COUNT]：静态注册到系统快速设置，各绑一条脚本。 */
class LinTileSlot1Service : LinScriptTileService() { override val slot = 1 }
class LinTileSlot2Service : LinScriptTileService() { override val slot = 2 }
class LinTileSlot3Service : LinScriptTileService() { override val slot = 3 }
class LinTileSlot4Service : LinScriptTileService() { override val slot = 4 }
class LinTileSlot5Service : LinScriptTileService() { override val slot = 5 }
class LinTileSlot6Service : LinScriptTileService() { override val slot = 6 }
class LinTileSlot7Service : LinScriptTileService() { override val slot = 7 }
class LinTileSlot8Service : LinScriptTileService() { override val slot = 8 }
class LinTileSlot9Service : LinScriptTileService() { override val slot = 9 }
class LinTileSlot10Service : LinScriptTileService() { override val slot = 10 }
