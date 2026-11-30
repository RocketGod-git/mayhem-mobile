package com.rocketgod.mayhem.core.cell

/*
 * NR polar code (38.212 5.3.1, 5.4.1): the reliability sequence, the input bit interleaver, the encoder used by the
 * tests, rate matching and its inverse, and a successive cancellation list decoder. LLRs are positive for a 0 bit.
 * Same as web polar.ts.
 */

/** Table 5.3.1.2-1: Q_0^1023, the bit channels in ascending order of reliability. */
private val Q1024 = intArrayOf(
    0, 1, 2, 4, 8, 16, 32, 3, 5, 64, 9, 6, 17, 10, 18, 128, 12, 33, 65, 20, 256, 34, 24, 36, 7, 129, 66, 512, 11, 40,
    68, 130, 19, 13, 48, 14, 72, 257, 21, 132, 35, 258, 26, 513, 80, 37, 25, 22, 136, 260, 264, 38, 514, 96, 67, 41,
    144, 28, 69, 42, 516, 49, 74, 272, 160, 520, 288, 528, 192, 544, 70, 44, 131, 81, 50, 73, 15, 320, 133, 52, 23,
    134, 384, 76, 137, 82, 56, 27, 97, 39, 259, 84, 138, 145, 261, 29, 43, 98, 515, 88, 140, 30, 146, 71, 262, 265,
    161, 576, 45, 100, 640, 51, 148, 46, 75, 266, 273, 517, 104, 162, 53, 193, 152, 77, 164, 768, 268, 274, 518, 54,
    83, 57, 521, 112, 135, 78, 289, 194, 85, 276, 522, 58, 168, 139, 99, 86, 60, 280, 89, 290, 529, 524, 196, 141, 101,
    147, 176, 142, 530, 321, 31, 200, 90, 545, 292, 322, 532, 263, 149, 102, 105, 304, 296, 163, 92, 47, 267, 385, 546,
    324, 208, 386, 150, 153, 165, 106, 55, 328, 536, 577, 548, 113, 154, 79, 269, 108, 578, 224, 166, 519, 552, 195,
    270, 641, 523, 275, 580, 291, 59, 169, 560, 114, 277, 156, 87, 197, 116, 170, 61, 531, 525, 642, 281, 278, 526,
    177, 293, 388, 91, 584, 769, 198, 172, 120, 201, 336, 62, 282, 143, 103, 178, 294, 93, 644, 202, 592, 323, 392,
    297, 770, 107, 180, 151, 209, 284, 648, 94, 204, 298, 400, 608, 352, 325, 533, 155, 210, 305, 547, 300, 109, 184,
    534, 537, 115, 167, 225, 326, 306, 772, 157, 656, 329, 110, 117, 212, 171, 776, 330, 226, 549, 538, 387, 308, 216,
    416, 271, 279, 158, 337, 550, 672, 118, 332, 579, 540, 389, 173, 121, 553, 199, 784, 179, 228, 338, 312, 704, 390,
    174, 554, 581, 393, 283, 122, 448, 353, 561, 203, 63, 340, 394, 527, 582, 556, 181, 295, 285, 232, 124, 205, 182,
    643, 562, 286, 585, 299, 354, 211, 401, 185, 396, 344, 586, 645, 593, 535, 240, 206, 95, 327, 564, 800, 402, 356,
    307, 301, 417, 213, 568, 832, 588, 186, 646, 404, 227, 896, 594, 418, 302, 649, 771, 360, 539, 111, 331, 214, 309,
    188, 449, 217, 408, 609, 596, 551, 650, 229, 159, 420, 310, 541, 773, 610, 657, 333, 119, 600, 339, 218, 368, 652,
    230, 391, 313, 450, 542, 334, 233, 555, 774, 175, 123, 658, 612, 341, 777, 220, 314, 424, 395, 673, 583, 355, 287,
    183, 234, 125, 557, 660, 616, 342, 316, 241, 778, 563, 345, 452, 397, 403, 207, 674, 558, 785, 432, 357, 187, 236,
    664, 624, 587, 780, 705, 126, 242, 565, 398, 346, 456, 358, 405, 303, 569, 244, 595, 189, 566, 676, 361, 706, 589,
    215, 786, 647, 348, 419, 406, 464, 680, 801, 362, 590, 409, 570, 788, 597, 572, 219, 311, 708, 598, 601, 651, 421,
    792, 802, 611, 602, 410, 231, 688, 653, 248, 369, 190, 364, 654, 659, 335, 480, 315, 221, 370, 613, 422, 425, 451,
    614, 543, 235, 412, 343, 372, 775, 317, 222, 426, 453, 237, 559, 833, 804, 712, 834, 661, 808, 779, 617, 604, 433,
    720, 816, 836, 347, 897, 243, 662, 454, 318, 675, 618, 898, 781, 376, 428, 665, 736, 567, 840, 625, 238, 359, 457,
    399, 787, 591, 678, 434, 677, 349, 245, 458, 666, 620, 363, 127, 191, 782, 407, 436, 626, 571, 465, 681, 246, 707,
    350, 599, 668, 790, 460, 249, 682, 573, 411, 803, 789, 709, 365, 440, 628, 689, 374, 423, 466, 793, 250, 371, 481,
    574, 413, 603, 366, 468, 655, 900, 805, 615, 684, 710, 429, 794, 252, 373, 605, 848, 690, 713, 632, 482, 806, 427,
    904, 414, 223, 663, 692, 835, 619, 472, 455, 796, 809, 714, 721, 837, 716, 864, 810, 606, 912, 722, 696, 377, 435,
    817, 319, 621, 812, 484, 430, 838, 667, 488, 239, 378, 459, 622, 627, 437, 380, 818, 461, 496, 669, 679, 724, 841,
    629, 351, 467, 438, 737, 251, 462, 442, 441, 469, 247, 683, 842, 738, 899, 670, 783, 849, 820, 728, 928, 791, 367,
    901, 630, 685, 844, 633, 711, 253, 691, 824, 902, 686, 740, 850, 375, 444, 470, 483, 415, 485, 905, 795, 473, 634,
    744, 852, 960, 865, 693, 797, 906, 715, 807, 474, 636, 694, 254, 717, 575, 913, 798, 811, 379, 697, 431, 607, 489,
    866, 723, 486, 908, 718, 813, 476, 856, 839, 725, 698, 914, 752, 868, 819, 814, 439, 929, 490, 623, 671, 739, 916,
    463, 843, 381, 497, 930, 821, 726, 961, 872, 492, 631, 729, 700, 443, 741, 845, 920, 382, 822, 851, 730, 498, 880,
    742, 445, 471, 635, 932, 687, 903, 825, 500, 846, 745, 826, 732, 446, 962, 936, 475, 853, 867, 637, 907, 487, 695,
    746, 828, 753, 854, 857, 504, 799, 255, 964, 909, 719, 477, 915, 638, 748, 944, 869, 491, 699, 754, 858, 478, 968,
    383, 910, 815, 976, 870, 917, 727, 493, 873, 701, 931, 756, 860, 499, 731, 823, 922, 874, 918, 502, 933, 743, 760,
    881, 494, 702, 921, 501, 876, 847, 992, 447, 733, 827, 934, 882, 937, 963, 747, 505, 855, 924, 734, 829, 965, 938,
    884, 506, 749, 945, 966, 755, 859, 940, 830, 911, 871, 639, 888, 479, 946, 750, 969, 508, 861, 757, 970, 919, 875,
    862, 758, 948, 977, 923, 972, 761, 877, 952, 495, 703, 935, 978, 883, 762, 503, 925, 878, 735, 993, 885, 939, 994,
    980, 926, 764, 941, 967, 886, 831, 947, 507, 889, 984, 751, 942, 996, 971, 890, 509, 949, 973, 1000, 892, 950, 863,
    759, 1008, 510, 979, 953, 763, 974, 954, 879, 981, 982, 927, 995, 765, 956, 887, 985, 997, 986, 943, 891, 998, 766,
    511, 988, 1001, 951, 1002, 893, 975, 894, 1009, 955, 1004, 1010, 957, 983, 958, 987, 1012, 999, 1016, 767, 989,
    1003, 990, 1005, 959, 1011, 1013, 895, 1006, 1014, 1017, 1018, 991, 1020, 1007, 1015, 1019, 1021, 1022, 1023
)
/** Table 5.3.1.1-1: the input interleaving pattern for K up to 164. */
private val PI_MAX = intArrayOf(
    0, 2, 4, 7, 9, 14, 19, 20, 24, 25, 26, 28, 31, 34, 42, 45, 49, 50, 51, 53, 54, 56, 58, 59, 61, 62, 65, 66, 67, 69,
    70, 71, 72, 76, 77, 81, 82, 83, 87, 88, 89, 91, 93, 95, 98, 101, 104, 106, 108, 110, 111, 113, 115, 118, 119, 120,
    122, 123, 126, 127, 129, 132, 134, 138, 139, 140, 1, 3, 5, 8, 10, 15, 21, 27, 29, 32, 35, 43, 46, 52, 55, 57, 60,
    63, 68, 73, 78, 84, 90, 92, 94, 96, 99, 102, 105, 107, 109, 112, 114, 116, 121, 124, 128, 130, 133, 135, 141, 6,
    11, 16, 22, 30, 33, 36, 44, 47, 64, 74, 79, 85, 97, 100, 103, 117, 125, 131, 136, 142, 12, 17, 23, 37, 48, 75, 80,
    86, 137, 143, 13, 18, 38, 144, 39, 145, 40, 146, 41, 147, 148, 149, 150, 151, 152, 153, 154, 155, 156, 157, 158,
    159, 160, 161, 162, 163
)
/** Table 5.4.1.1-1: the sub-block interleaver pattern. */
val POLAR_SUBBLOCK = intArrayOf(0, 1, 2, 4, 3, 5, 6, 7, 8, 16, 9, 17, 10, 18, 11, 19, 12, 20, 13, 21, 14, 22, 15, 23, 24, 25, 26, 28, 27, 29, 30, 31)

/** The bit channels that carry information for (N, K): the K most reliable below N (no parity check bits). */
fun polarInfoSet(n: Int, k: Int): ByteArray {
    val q = Q1024.filter { it < n }
    val mask = ByteArray(n)
    for (i in q.size - k until q.size) mask[q[i]] = 1
    return mask
}
/** Pi(k) for the input interleaver (I_IL = 1, used by PBCH and DCI). */
fun polarInputInterleaver(k: Int): IntArray {
    val out = IntArray(k); var j = 0
    for (p in PI_MAX) if (p >= 164 - k) out[j++] = p - (164 - k)
    return out
}
/** J(n) of the sub-block interleaver: y_n = d_J(n). */
fun polarSubblockJ(n: Int): IntArray { val s = n / 32; return IntArray(n) { POLAR_SUBBLOCK[32 * it / n] * s + it % s } }
/** d = u G_N, with G_N the n-fold Kronecker power of [1 0; 1 1]. */
fun polarTransform(u: ByteArray): ByteArray {
    val d = u.copyOf(); val n = d.size; var h = 1
    while (h < n) { var i = 0; while (i < n) { for (j in i until i + h) d[j] = (d[j].toInt() xor d[j + h].toInt()).toByte(); i += 2 * h }; h = h shl 1 }
    return d
}
/** Encodes c (K bits, CRC attached): input interleaving, polar transform, sub-block interleaving, rate matching to E. */
fun polarEncode(c: ByteArray, n: Int, e: Int, interleave: Boolean): ByteArray {
    val k = c.size; val pi = if (interleave) polarInputInterleaver(k) else null; val info = polarInfoSet(n, k); val u = ByteArray(n)
    var j = 0
    for (i in 0 until n) if (info[i].toInt() != 0) { u[i] = (c[pi?.get(j) ?: j].toInt() and 1).toByte(); j++ }
    val d = polarTransform(u); val jj = polarSubblockJ(n); val y = ByteArray(n) { d[jj[it]] }
    return when {
        e >= n -> ByteArray(e) { y[it % n] }
        k.toDouble() / e <= 7.0 / 16 -> ByteArray(e) { y[it + n - e] }
        else -> ByteArray(e) { y[it] }
    }
}
/** Inverse of the rate matching and sub-block interleaving: LLRs of d. */
fun polarDematch(e: FloatArray, n: Int, k: Int): FloatArray {
    val ee = e.size; val y = FloatArray(n)
    if (ee >= n) for (i in 0 until ee) y[i % n] += e[i]
    else if (k.toDouble() / ee <= 7.0 / 16) for (i in 0 until ee) y[i + n - ee] = e[i]
    else { for (i in 0 until ee) y[i] = e[i]; for (i in ee until n) y[i] = 1e4f }
    val jj = polarSubblockJ(n); val d = FloatArray(n)
    for (i in 0 until n) d[jj[i]] = y[i]
    return d
}

private class PolarPath(val a: Array<FloatArray>, val b: Array<ByteArray>, val left: Array<ByteArray>, val u: ByteArray, var pm: Double) {
    fun copy() = PolarPath(Array(a.size) { a[it].copyOf() }, Array(b.size) { b[it].copyOf() }, Array(left.size) { left[it].copyOf() }, u.copyOf(), pm)
}
private fun pf(x: Float, y: Float): Float { val m = minOf(kotlin.math.abs(x), kotlin.math.abs(y)); return if ((x < 0) != (y < 0)) -m else m }

/** Successive cancellation list decoding of d (LLRs, N a power of two). The decoded u vectors, best path first. */
fun polarScl(d: FloatArray, info: ByteArray, listSize: Int = 8): List<ByteArray> {
    val n = d.size; val levels = Integer.numberOfTrailingZeros(n)
    val root = PolarPath(Array(levels + 1) { FloatArray(1 shl it) }, Array(levels + 1) { ByteArray(1 shl it) },
        Array(levels + 1) { ByteArray(if (it == 0) 0 else 1 shl (it - 1)) }, ByteArray(n), 0.0)
    d.copyInto(root.a[levels])
    var bit = 0
    fun rec(p0: List<PolarPath>, s: Int): List<PolarPath> {
        if (s == 0) {
            val i = bit++
            if (info[i].toInt() == 0) { for (p in p0) { val l = p.a[0][0]; if (l < 0) p.pm -= l; p.b[0][0] = 0; p.u[i] = 0 }; return p0 }
            data class Cand(val p: PolarPath, val v: Int, val pm: Double)
            val cand = ArrayList<Cand>()
            for (p in p0) { val l = p.a[0][0].toDouble(); cand.add(Cand(p, 0, p.pm + if (l < 0) -l else 0.0)); cand.add(Cand(p, 1, p.pm + if (l > 0) l else 0.0)) }
            cand.sortBy { it.pm }
            val keep = cand.take(listSize); val used = HashSet<PolarPath>()
            val objs = keep.map { c -> if (c.p in used) c.p.copy() else { used.add(c.p); c.p } }
            keep.forEachIndexed { j, c -> val q = objs[j]; q.pm = c.pm; q.b[0][0] = c.v.toByte(); q.u[i] = c.v.toByte() }
            return objs
        }
        val h = 1 shl (s - 1)
        for (p in p0) { val a = p.a[s]; val o = p.a[s - 1]; for (j in 0 until h) o[j] = pf(a[j], a[j + h]) }
        var ps = rec(p0, s - 1)
        for (p in ps) { val a = p.a[s]; val o = p.a[s - 1]; val l = p.left[s]; p.b[s - 1].copyInto(l); for (j in 0 until h) o[j] = if (l[j].toInt() != 0) a[j + h] - a[j] else a[j + h] + a[j] }
        ps = rec(ps, s - 1)
        for (p in ps) { val bb = p.b[s]; val l = p.left[s]; val r = p.b[s - 1]; for (j in 0 until h) { bb[j] = (l[j].toInt() xor r[j].toInt()).toByte(); bb[j + h] = r[j] } }
        return ps
    }
    return rec(listOf(root), levels).sortedBy { it.pm }.map { it.u }
}
/** The K message bits (CRC included) from a decoded u: info channels in order, then the input interleaving undone. */
fun polarBits(u: ByteArray, info: ByteArray, k: Int, interleave: Boolean): ByteArray {
    val cp = ByteArray(k); var j = 0
    for (i in u.indices) if (info[i].toInt() != 0) cp[j++] = u[i]
    if (!interleave) return cp
    val pi = polarInputInterleaver(k); val c = ByteArray(k)
    for (x in 0 until k) c[pi[x]] = cp[x]
    return c
}
