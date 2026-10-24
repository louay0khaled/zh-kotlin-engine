package zhe.render3d

import zhe.w3d.Vec3
import kotlin.math.sqrt

/**
 * Minimal 4x4 matrix for bind-pose placement and camera work.
 * Row-major storage, column-vector convention: out = M * (x, y, z, 1).
 * W3D world space is Z-up (x east, y north, z up), same as the game's.
 */
class Mat4(val m: FloatArray) {
    init {
        require(m.size == 16) { "Mat4 needs 16 floats" }
    }

    /** this * other (apply [other] first, then this). */
    operator fun times(other: Mat4): Mat4 {
        val a = m; val b = other.m
        val out = FloatArray(16)
        for (row in 0..3) {
            for (col in 0..3) {
                var s = 0f
                for (k in 0..3) s += a[row * 4 + k] * b[k * 4 + col]
                out[row * 4 + col] = s
            }
        }
        return Mat4(out)
    }

    fun transformPoint(p: Vec3): Vec3 {
        val x = m[0] * p.x + m[1] * p.y + m[2] * p.z + m[3]
        val y = m[4] * p.x + m[5] * p.y + m[6] * p.z + m[7]
        val z = m[8] * p.x + m[9] * p.y + m[10] * p.z + m[11]
        val w = m[12] * p.x + m[13] * p.y + m[14] * p.z + m[15]
        return if (w != 0f && w != 1f) Vec3(x / w, y / w, z / w) else Vec3(x, y, z)
    }

    /**
     * Transform a direction (normals). Bind-pose pivot matrices are pure
     * rotation + translation (W3D pivots carry no scale), so the upper 3x3
     * applies directly and the result just needs renormalizing.
     */
    /**
     * Inverse of a rigid transform (orthonormal rotation + translation,
     * no scale/shear — every W3D pivot matrix qualifies): the transpose
     * of the rotation over the negated rotated translation. Slice 16
     * uses it to express part geometry in its pivot's local space.
     */
    fun inversedRigid(): Mat4 {
        val r = m
        // R^T
        val i00 = r[0]; val i01 = r[4]; val i02 = r[8]
        val i10 = r[1]; val i11 = r[5]; val i12 = r[9]
        val i20 = r[2]; val i21 = r[6]; val i22 = r[10]
        val tx = r[3]; val ty = r[7]; val tz = r[11]
        return Mat4(
            floatArrayOf(
                i00, i01, i02, -(i00 * tx + i01 * ty + i02 * tz),
                i10, i11, i12, -(i10 * tx + i11 * ty + i12 * tz),
                i20, i21, i22, -(i20 * tx + i21 * ty + i22 * tz),
                0f, 0f, 0f, 1f
            )
        )
    }

    fun transformDirection(d: Vec3): Vec3 {
        val x = m[0] * d.x + m[1] * d.y + m[2] * d.z
        val y = m[4] * d.x + m[5] * d.y + m[6] * d.z
        val z = m[8] * d.x + m[9] * d.y + m[10] * d.z
        val len = sqrt(x * x + y * y + z * z)
        return if (len > 1e-9f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 0f)
    }

    companion object {
        fun identity(): Mat4 = Mat4(
            floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
            )
        )

        fun translation(t: Vec3): Mat4 = Mat4(
            floatArrayOf(
                1f, 0f, 0f, t.x,
                0f, 1f, 0f, t.y,
                0f, 0f, 1f, t.z,
                0f, 0f, 0f, 1f
            )
        )

        /**
         * Rotation matrix from a W3D pivot quaternion. W3D stores the
         * quaternion as (x, y, z, w) with w the scalar part (the WW3D
         * Quaternion memory layout in w3d_file.h / quat.h).
         */
        fun fromQuaternion(q: Quat): Mat4 {
            var x = q.x; var y = q.y; var z = q.z; var w = q.w
            val len = sqrt(x * x + y * y + z * z + w * w)
            if (len < 1e-9f) return identity()
            x /= len; y /= len; z /= len; w /= len
            val xx = x * x; val yy = y * y; val zz = z * z
            val xy = x * y; val xz = x * z; val yz = y * z
            val xw = x * w; val yw = y * w; val zw = z * w
            return Mat4(
                floatArrayOf(
                    1f - 2f * (yy + zz), 2f * (xy - zw), 2f * (xz + yw), 0f,
                    2f * (xy + zw), 1f - 2f * (xx + zz), 2f * (yz - xw), 0f,
                    2f * (xz - yw), 2f * (yz + xw), 1f - 2f * (xx + yy), 0f,
                    0f, 0f, 0f, 1f
                )
            )
        }

        /** Local pivot transform: T(translation) * R(rotation). */
        fun pivotLocal(t: Vec3, q: Quat): Mat4 = translation(t) * fromQuaternion(q)

        /**
         * Rotation about the +Z (up) axis by [angleRad], counter-clockwise
         * seen from above (+X rotates toward +Y). This is the map object's
         * facing convention: angle 0 faces +X (east), positive angles turn
         * toward +Y (north). Used to place map objects in a scene.
         */
        fun rotationZ(angleRad: Float): Mat4 {
            val c = kotlin.math.cos(angleRad)
            val s = kotlin.math.sin(angleRad)
            return Mat4(
                floatArrayOf(
                    c, -s, 0f, 0f,
                    s, c, 0f, 0f,
                    0f, 0f, 1f, 0f,
                    0f, 0f, 0f, 1f
                )
            )
        }
    }
}

/** W3D pivot rotation quaternion, stored (x, y, z, w) with w scalar. */
data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {

    /**
     * Hamilton product: (this * o) is the rotation that applies [o]
     * first, then this — i.e. fromQuaternion(a * b) ==
     * fromQuaternion(a) * fromQuaternion(b) under the column-vector
     * convention used by [Mat4].
     */
    operator fun times(o: Quat): Quat = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z
    )

    fun normalized(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len < 1e-9f) Quat(0f, 0f, 0f, 1f) else Quat(x / len, y / len, z / len, w / len)
    }

    fun dot(o: Quat): Float = x * o.x + y * o.y + z * o.z + w * o.w

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        /**
         * Spherical linear interpolation along the shortest arc
         * (q and -q are the same rotation; the sign is folded first).
         * Falls back to normalized lerp for near-parallel inputs.
         */
        fun slerp(a: Quat, b: Quat, t: Float): Quat {
            var bx = b.x; var by = b.y; var bz = b.z; var bw = b.w
            var dot = a.dot(b)
            if (dot < 0f) {
                bx = -bx; by = -by; bz = -bz; bw = -bw
                dot = -dot
            }
            if (dot > 0.9995f) {
                return Quat(
                    a.x + t * (bx - a.x), a.y + t * (by - a.y),
                    a.z + t * (bz - a.z), a.w + t * (bw - a.w)
                ).normalized()
            }
            val theta = kotlin.math.acos(dot.coerceIn(-1f, 1f))
            val sinTheta = kotlin.math.sin(theta)
            val wa = kotlin.math.sin((1f - t) * theta) / sinTheta
            val wb = kotlin.math.sin(t * theta) / sinTheta
            return Quat(
                wa * a.x + wb * bx, wa * a.y + wb * by,
                wa * a.z + wb * bz, wa * a.w + wb * bw
            )
        }
    }
}
