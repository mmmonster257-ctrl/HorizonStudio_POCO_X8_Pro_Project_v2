package com.example.horizonstudio

import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Кватернионы как DoubleArray(w, x, y, z). Все матрицы — row-major 3x3. */
object Quat {
    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val w = a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3]
        val x = a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2]
        val y = a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1]
        val z = a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]
        return doubleArrayOf(w, x, y, z)
    }

    fun conj(a: DoubleArray) = doubleArrayOf(a[0], -a[1], -a[2], -a[3])

    fun normalize(q: DoubleArray): DoubleArray {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n < 1e-12) return doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        return doubleArrayOf(q[0] / n, q[1] / n, q[2] / n, q[3] / n)
    }

    /** Линейная интерполяция с нормализацией (для малых углов неотличима от slerp). */
    fun nlerp(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
        val dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
        val s = if (dot < 0) -1.0 else 1.0
        return normalize(
            doubleArrayOf(
                a[0] + (s * b[0] - a[0]) * t,
                a[1] + (s * b[1] - a[1]) * t,
                a[2] + (s * b[2] - a[2]) * t,
                a[3] + (s * b[3] - a[3]) * t
            )
        )
    }

    /** Вектор поворота (ось * угол, рад). */
    fun toRotVec(q0: DoubleArray): DoubleArray {
        val q = if (q0[0] < 0) doubleArrayOf(-q0[0], -q0[1], -q0[2], -q0[3]) else q0
        val vn = sqrt(q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (vn < 1e-12) return doubleArrayOf(0.0, 0.0, 0.0)
        val angle = 2.0 * acos(q[0].coerceIn(-1.0, 1.0))
        val k = angle / vn
        return doubleArrayOf(q[1] * k, q[2] * k, q[3] * k)
    }

    fun fromRotVec(v: DoubleArray): DoubleArray {
        val a = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (a < 1e-12) return doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val s = sin(a / 2) / a
        return doubleArrayOf(cos(a / 2), v[0] * s, v[1] * s, v[2] * s)
    }

    /** Матрица поворота (формула Родрига) из вектора поворота. */
    fun rotVecToMatrix(v: DoubleArray, out: DoubleArray) {
        val a = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (a < 1e-12) {
            out[0] = 1.0; out[1] = 0.0; out[2] = 0.0
            out[3] = 0.0; out[4] = 1.0; out[5] = 0.0
            out[6] = 0.0; out[7] = 0.0; out[8] = 1.0
            return
        }
        val x = v[0] / a; val y = v[1] / a; val z = v[2] / a
        val c = cos(a); val s = sin(a); val t = 1 - c
        out[0] = t * x * x + c;     out[1] = t * x * y - s * z; out[2] = t * x * z + s * y
        out[3] = t * x * y + s * z; out[4] = t * y * y + c;     out[5] = t * y * z - s * x
        out[6] = t * x * z - s * y; out[7] = t * y * z + s * x; out[8] = t * z * z + c
    }
}
