package com.duckchess.live

import com.duckchess.live.engine.StockfishEngineAssets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StockfishEngineAssetsTest {
    private fun elfHeader(machine: Int = 183, elfClass: Int = 2, dataEncoding: Int = 1): ByteArray =
        ByteArray(20).apply {
            this[0] = 0x7f.toByte()
            this[1] = 'E'.code.toByte()
            this[2] = 'L'.code.toByte()
            this[3] = 'F'.code.toByte()
            this[4] = elfClass.toByte()
            this[5] = dataEncoding.toByte()
            this[18] = (machine and 0xff).toByte()
            this[19] = ((machine ushr 8) and 0xff).toByte()
        }

    @Test fun acceptsArm64Elf64LittleEndianExecutableHeader() {
        assertTrue(StockfishEngineAssets.isArm64ElfHeader(elfHeader()))
    }

    @Test fun rejectsOtherElfMachineTypes() {
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(elfHeader(machine = 62)))
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(elfHeader(machine = 40)))
    }

    @Test fun rejectsWrongElfClassAndEndianness() {
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(elfHeader(elfClass = 1)))
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(elfHeader(dataEncoding = 2)))
    }

    @Test fun rejectsTruncatedOrNonElfHeaders() {
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(ByteArray(19)))
        assertFalse(StockfishEngineAssets.isArm64ElfHeader(ByteArray(20)))
    }
}
