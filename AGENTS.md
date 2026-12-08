# LivingCity — Project Instructions

## Purpose

LivingCity simulates a persistent civilization with history, stories, and a future inside Minecraft.

Prioritize meaningful gameplay, large-scale simulation, low computational cost, and long-term extensibility.

## Sources of Truth

Read relevant project documentation before changing system behavior:

- `../02-项目笔记/00-总览/项目总览.md`
- `../02-项目笔记/00-总览/04-规范与决策/`
- Relevant subsystem design documents.
- `README.md` and current regression tests.
- `gradle.properties` for actual versions.

Inspect current code rather than relying on historical descriptions. Report conflicts between implementation and confirmed design decisions.

Keep design documentation organized by layer, system, and subsystem.

## Architectural Invariants

- **Core:** Authoritative logical simulation, independent of Minecraft entity materialization and chunk availability.
- **Sensor:** Supplies observations and required validation data.
- **Presentation:** Asynchronously materializes committed logical state.

Logical correctness takes precedence over synchronization speed.

New ordinary spatial buildings require valid logical placement and reservation before economic delivery. Preserve existing virtual-facility exceptions and legacy economic capabilities during migration.

The logical map reads committed spatial state, not physical construction progress.

## Execution Semantics

Classify operations by dependency, not by source directory:

- **Hard-blocking:** Required results must resolve before the dependent logical transaction commits. Computation may span ticks without blocking the server thread.
- **Semi-blocking:** Downstream operations wait, but independent core simulation continues.
- **Non-blocking:** Rendering, diagnostics, and optional background work.

Physical construction must never implicitly gate logical placement or economic progression.

Budget exhaustion means unfinished work, not success. Explicit rejection or deferral must not cause permanent simulation stalls.

## Engineering Requirements

- Preserve save compatibility, stable identifiers, and exactly-once economic settlement.
- Reuse shared spatial indexes, schedulers, and registries.
- Avoid per-entity simulation where aggregation provides equivalent gameplay.
- Prefer bounded local queries, incremental updates, and versioned caches.
- Do not impose permanent city-size limits merely to control per-tick workloads.
- Preserve civilization-policy extension points.
- Do not require final building assets for logical simulation.

## Regression Checklist

For relevant changes, check:

- Economic delivery without valid logical placement.
- Physical construction blocking subsequent placement.
- Incorrect hard/semi-blocking dependencies.
- Road connectivity, block closure, and reservation conflicts.
- Terrain validation and player protection.
- Cache invalidation after algorithm changes.
- Save/reload consistency and duplicate settlement.
- Multi-city fairness and high-speed simulation.
- Missing assets and unloaded chunks.

## Acceptance

Use relevant core regressions, saved-world fixtures, and Minecraft integration tests.

For procedural planning, inspect generated layouts across multiple seeds, terrain types, and city sizes. Compilation alone is insufficient.

For optimization, compare both performance and simulation correctness under equivalent inputs.

Verify that the logical world continues developing with physical world writes disabled.

Explicitly report unperformed in-game tests.

Keep documentation synchronized with actual implementation. Store detailed architectural knowledge in project notes, not this instruction file.

Respond to the user in Chinese.
