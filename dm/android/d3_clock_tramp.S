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
