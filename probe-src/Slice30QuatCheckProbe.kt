package probe

import zhe.render3d.Mat4
import zhe.render3d.Quat
import zhe.w3d.Vec3

/**
 * Slice 30 Phase B check: does Mat4.fromQuaternion(q).transformDirection
 * apply the SAME rotation as the quaternion sandwich q * v * q^-1
 * (the formula probe 7/8 proved for the animator translation frame)?
 */
fun main() {
    val q = Quat(-0.48257154f, 0.4659408f, -0.53014416f, 0.51862407f).normalized() // BONE-GUN bind
    val v = Vec3(-3.44f, 0.31f, 0.12f)
    val viaMat = Mat4.fromQuaternion(q).transformDirection(v)
    val qc = Quat(-q.x, -q.y, -q.z, q.w)
    val rr = q * Quat(v.x, v.y, v.z, 0f) * qc
    val viaQuat = Vec3(rr.x, rr.y, rr.z)
    val qc2 = Quat(-q.x, -q.y, -q.z, q.w)
    val rr2 = qc2 * Quat(v.x, v.y, v.z, 0f) * q
    val viaQuatInv = Vec3(rr2.x, rr2.y, rr2.z)
    println("viaMat     = $viaMat")
    println("viaQuat q  = $viaQuat")
    println("viaQuat q-1= $viaQuatInv")
    println("================ QUAT CHECK DONE ================")
}
