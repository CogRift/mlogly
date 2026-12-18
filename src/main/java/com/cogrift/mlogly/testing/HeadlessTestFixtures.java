package com.cogrift.mlogly.testing;

import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.world.blocks.logic.LogicBlock;
import mindustry.world.blocks.logic.MemoryBlock;

/**
 * Test-only fixture builder. The only entry point is guarded by MLOGLY_TEST_FIXTURES
 * in server command registration; it is not exposed through the Agent HTTP API.
 */
public final class HeadlessTestFixtures {
    private HeadlessTestFixtures() {}

    public static Fixture createProcessorMemoryWorld() {
        Vars.world.loadGenerator(16, 16, tiles -> {
            tiles.fill();
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    tiles.get(x, y).setFloor((mindustry.world.blocks.environment.Floor) Blocks.stone);
                }
            }

            tiles.get(2, 2).setBlock(Blocks.microProcessor, Team.sharded, 0);
            tiles.get(8, 2).setBlock(Blocks.memoryCell, Team.sharded, 0);
            tiles.get(2, 8).setBlock(Blocks.logicProcessor, Team.sharded, 0);
            tiles.get(8, 8).setBlock(Blocks.memoryBank, Team.sharded, 0);
        });

        LogicBlock.LogicBuild micro = requireLogic(2, 2, "micro-processor");
        MemoryBlock.MemoryBuild cell = requireMemory(8, 2, 64, "memory-cell");
        LogicBlock.LogicBuild logic = requireLogic(2, 8, "logic-processor");
        MemoryBlock.MemoryBuild bank = requireMemory(8, 8, 512, "memory-bank");

        configureProcessor(micro, cell, "set mlogly_probe 7");
        configureProcessor(logic, bank, "set mlogly_probe 11");

        return new Fixture(micro.id, cell.id, logic.id, bank.id);
    }

    private static LogicBlock.LogicBuild requireLogic(int x, int y, String expectedBlock) {
        Building building = Vars.world.build(x, y);
        if (!(building instanceof LogicBlock.LogicBuild logic) || !expectedBlock.equals(logic.block.name)) {
            throw new IllegalStateException("Expected " + expectedBlock + " at " + x + "," + y);
        }
        return logic;
    }

    private static MemoryBlock.MemoryBuild requireMemory(int x, int y, int capacity, String expectedBlock) {
        Building building = Vars.world.build(x, y);
        if (!(building instanceof MemoryBlock.MemoryBuild memory)
            || !expectedBlock.equals(memory.block.name)
            || ((MemoryBlock) memory.block).memoryCapacity != capacity) {
            throw new IllegalStateException("Expected " + expectedBlock + " capacity " + capacity + " at " + x + "," + y);
        }
        return memory;
    }

    private static void configureProcessor(LogicBlock.LogicBuild processor, Building memory, String source) {
        processor.updateCode(source);
        processor.enabled = false;
        if (!processor.validLink(memory)) {
            throw new IllegalStateException("Fixture memory is outside processor link range or team");
        }
        LogicBlock.LogicLink link = new LogicBlock.LogicLink(
            memory.tileX(), memory.tileY(), processor.findLinkName(memory.block), true);
        link.trySet(processor.executor, memory);
        processor.links.add(link);
        processor.updateLinks();
        processor.updateTile();
        if (processor.links.size != 1 || !processor.links.first().valid) {
            throw new IllegalStateException("Fixture processor failed to link its memory block");
        }
    }

    public record Fixture(int microProcessorId, int memoryCellId,
                          int logicProcessorId, int memoryBankId) {}
}
