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

// [D3] ARM64 trampoline for PowerAPI_DoPayload damage multiplier (main+0x97f668..0x97f678).
// Direct 4-word absolute jump avoids guest-AS near-range mmap limits: runs `mov x21, x26` +
// `bl main+0x7b2990`, calls `d3_mods_damage(x21, sp+0xdc)`, runs `ldrb w8, [x0, #0x19a]`,
// and branches to main+0x97f678 (or main+0x97f6c8 if bit 1 of w8 is clear).
    .globl d3_damage_tramp
    .hidden d3_damage_tramp
    .type d3_damage_tramp, %function
d3_damage_tramp:
    mov x21, x26
    adrp x16, g_d3_mods_base
    ldr x16, [x16, :lo12:g_d3_mods_base]
    mov x17, #0x2990
    movk x17, #0x7b, lsl #16
    add x16, x16, x17
    blr x16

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
    adrp x16, g_d3_mods_base
    ldr x16, [x16, :lo12:g_d3_mods_base]
    tbz w8, #1, .Ldmg_skip
    mov x17, #0xf678
    movk x17, #0x97, lsl #16
    add x16, x16, x17
    br x16
.Ldmg_skip:
    mov x17, #0xf6c8
    movk x17, #0x97, lsl #16
    add x16, x16, x17
    br x16
    .size d3_damage_tramp, .-d3_damage_tramp

// [D3] ARM64 trampoline for Monster Density in sActorAddForSpawnItem (main+0x94d894..0x94d8a4).
// Executes the 5 replaced instructions, scales `s8` by live `g_d3_density`, caps at 200.0f,
// and branches directly to main+0x94d8a8.
    .globl d3_density_tramp
    .hidden d3_density_tramp
    .type d3_density_tramp, %function
d3_density_tramp:
    scvtf s0, w23
    ldr s1, [x21, #0x1c]
    fmul s3, s1, s0
    ldr s1, [x22, #0x48]
    fmul s8, s3, s1
    adrp x16, g_d3_density
    ldr s16, [x16, :lo12:g_d3_density]
    fmul s8, s8, s16
    movz w17, #0x4348, lsl #16      // 200.0f (IEEE-754)
    fmov s17, w17
    fminnm s8, s8, s17
    adrp x16, g_d3_mods_base
    ldr x16, [x16, :lo12:g_d3_mods_base]
    mov x17, #0xd8a8
    movk x17, #0x94, lsl #16
    add x16, x16, x17
    br x16
    .size d3_density_tramp, .-d3_density_tramp
