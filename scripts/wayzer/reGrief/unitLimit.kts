package wayzer.reGrief

import arc.Events
import mindustry.gen.Unit

// 单位清理与压力保护已统一交由 serverPressure + serverPressureActions 维护；
// 本脚本仅保留原版敌方刷怪溢出与终结波保护。

listen<EventType.UnitSpawnEvent> { e ->
    if (e.unit.team == state.rules.waveTeam && e.unit.team.data().unitCount > 5000 && !state.gameOver) {
        broadcast("[red]敌方单位超过5000,自动投降".with())
        state.gameOver = true
        Events.fire(EventType.GameOverEvent(state.rules.waveTeam))
        Core.app.post {
            Groups.unit.filter { it.team == state.rules.waveTeam }.forEach(Unit::kill)
        }
    }
}

var gameOverWave = -1
listen<EventType.ResetEvent> { gameOverWave = -1 }

fun checkNextWave() {
    val flySpawn = spawner.countFlyerSpawns()
    val groundSpawn = spawner.countGroundSpawns()
    val sum = state.rules.spawns.sum {
        it.getSpawned(state.wave) * when {
            it.spawn != -1 -> 1
            it.type.flying -> flySpawn
            else -> groundSpawn
        }
    }
    if (sum >= 3000) {
        state.rules.spawns.clear()
        gameOverWave = state.wave
    }
}

listen<EventType.WorldLoadEvent> { checkNextWave() }
listen<EventType.WaveEvent> {
    if (gameOverWave > 0 && state.wave > gameOverWave && !state.gameOver) {
        broadcast("[red]到达终结波,自动投降".with())
        state.gameOver = true
        Events.fire(EventType.GameOverEvent(state.rules.waveTeam))
        return@listen
    }
    checkNextWave()
}
