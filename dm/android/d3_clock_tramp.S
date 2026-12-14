// [D3] ARM64 trampoline for CActorMovement::Interpolate (main+0x2b6f40..0x2b6f50).
// Preserves all live argument/SIMD registers, calls d3_actor_time(cg, mv, orig),
// restores registers, sets s0, s2, x8, and resumes at main+0x2b6f54.
    .text
    .p2align 2
    .globl d3_actor_time_tramp
    .hidden d3_actor_time_tramp
    .type d3_actor_time_tramp, %function
d3_actor_time_tramp:
    adrp x16, g_d3_clock_base
    ldr x16, [x16, :lo12:g_d3_clock_base]
    mov x17, #0xa840
    movk x17, #0x114, lsl #16
    ldr x8, [x16, x17]          // x8 = *(base + 0x114a840) == game
    ldr x8, [x8, #0x10]         // x8 = *(game + 0x10) == cg
    ldr w17, [x8, #0x60]        // orig = *(uint32_t *)(cg + 0x60)

    stp x29, x30, [sp, #-16]!
    stp x0, x1, [sp, #-16]!
    stp x2, x3, [sp, #-16]!
    stp x4, x5, [sp, #-16]!
    stp x6, x7, [sp, #-16]!
    stp x8, x16, [sp, #-16]!
    stp q0, q1, [sp, #-32]!
    stp q2, q3, [sp, #-32]!
    stp q4, q5, [sp, #-32]!
    stp q6, q7, [sp, #-32]!

    mov x1, x0                  // mv = saved x0
    mov x0, x8                  // cg
    mov w2, w17                 // orig
    bl d3_actor_time
    mov w17, w0                 // return float bits

    ldp q6, q7, [sp], #32
    ldp q4, q5, [sp], #32
    ldp q2, q3, [sp], #32
    ldp q0, q1, [sp], #32
    ldp x8, x16, [sp], #16
    ldp x6, x7, [sp], #16
    ldp x4, x5, [sp], #16
    ldp x2, x3, [sp], #16
    ldp x0, x1, [sp], #16
    ldp x29, x30, [sp], #16

    ldr s0, [x0, #0x238]
    fmov s2, w17
    mov x17, #0x6f54
    movk x17, #0x2b, lsl #16
    add x16, x16, x17
    br x16
    .size d3_actor_time_tramp, .-d3_actor_time_tramp

// [D3] ARM64 trampoline for PowerAPI_DoPayload damage multiplier (main+0x97f670).
// Invoked via `bl <near_stub>` which sets x30 = main+0x97f674. Preserves all caller-saved GP/SIMD
// registers + NZCV, passes x0 = x21 (target ACD) and x1 = original sp + 0xdc (7 floats) to
// d3_mods_damage(target_acd, dmg), restores state, executes replaced `ldrb w8, [x0, #0x19a]`, and returns.
    .globl d3_damage_tramp
    .hidden d3_damage_tramp
    .type d3_damage_tramp, %function
d3_damage_tramp:
    stp x29, x30, [sp, #-16]!
    stp x0, x1, [sp, #-16]!
    stp x2, x3, [sp, #-16]!
    stp x4, x5, [sp, #-16]!
    stp x6, x7, [sp, #-16]!
    stp x8, x9, [sp, #-16]!
    stp x10, x11, [sp, #-16]!
    stp x12, x13, [sp, #-16]!
    stp x14, x15, [sp, #-16]!
    stp x16, x17, [sp, #-16]!
    mrs x9, nzcv
    stp x9, x19, [sp, #-16]!
    stp q0, q1, [sp, #-32]!
    stp q2, q3, [sp, #-32]!
    stp q4, q5, [sp, #-32]!
    stp q6, q7, [sp, #-32]!

    mov x0, x21
    add x1, sp, #524
    bl d3_mods_damage

    ldp q6, q7, [sp], #32
    ldp q4, q5, [sp], #32
    ldp q2, q3, [sp], #32
    ldp q0, q1, [sp], #32
    ldp x9, x19, [sp], #16
    msr nzcv, x9
    ldp x16, x17, [sp], #16
    ldp x14, x15, [sp], #16
    ldp x12, x13, [sp], #16
    ldp x10, x11, [sp], #16
    ldp x8, x9, [sp], #16
    ldp x6, x7, [sp], #16
    ldp x4, x5, [sp], #16
    ldp x2, x3, [sp], #16
    ldp x0, x1, [sp], #16
    ldp x29, x30, [sp], #16

    ldrb w8, [x0, #0x19a]
    ret
    .size d3_damage_tramp, .-d3_damage_tramp

// [D3] ARM64 trampoline for Monster Density in sActorAddForSpawnItem (main+0x94d8a4).
// Invoked via `bl <near_stub>` on ordinary (MR_NORMAL) monster packs only; executes replaced
// `fmul s8, s3, s1`, scales by live `g_d3_density`, caps at 200.0f, and returns to main+0x94d8a8.
    .globl d3_density_tramp
    .hidden d3_density_tramp
    .type d3_density_tramp, %function
d3_density_tramp:
    fmul s8, s3, s1
    adrp x16, g_d3_density
    ldr s16, [x16, :lo12:g_d3_density]
    fmul s8, s8, s16
    movz w17, #0x4348, lsl #16      // 200.0f (IEEE-754)
    fmov s17, w17
    fminnm s8, s8, s17
    ret
    .size d3_density_tramp, .-d3_density_tramp
