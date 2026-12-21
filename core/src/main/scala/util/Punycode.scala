package dispatch

/**
 * Punycode encoder, RFC 3492.
 *
 * `java.net.IDN` implements IDNA2003, whose tables only know the code points
 * that were assigned in Unicode 3.2. It rejects any label holding a code point
 * assigned since — most emoji included — with "An unassigned code point was
 * found in the input". Encoding such a label directly as punycode has no
 * unicode tables and so works for every code point.
 *
 * This is the raw RFC 3492 encoding only: no normalization, case folding or
 * validation of the input. Callers normalize the label (NFC, lower case) and
 * check it before calling [[encode]].
 */
private[dispatch] object Punycode {
  private final val Base = 36
  private final val TMin = 1
  private final val TMax = 26
  private final val Skew = 38
  private final val Damp = 700
  private final val InitialBias = 72
  private final val InitialN = 128

  /** Encode a label, returning everything after the "xn--" prefix. */
  def encode(label: String): String = {
    val codePoints = label.codePoints().toArray
    val out = new StringBuilder

    // The basic code points (ASCII) come first, followed by a delimiter when
    // there is at least one of them.
    val basic = codePoints.count(_ < 0x80)
    codePoints.foreach { cp => if (cp < 0x80) out.append(cp.toChar) }
    if (basic > 0) out.append('-')

    var n = InitialN
    var delta = 0
    var bias = InitialBias
    var handled = basic

    while (handled < codePoints.length) {
      // The smallest code point that hasn't been handled yet.
      var m = Int.MaxValue
      codePoints.foreach { cp => if (cp >= n && cp < m) m = cp }
      delta += (m - n) * (handled + 1)
      n = m

      var i = 0
      while (i < codePoints.length) {
        val cp = codePoints(i)
        if (cp < n) {
          delta += 1
        } else if (cp == n) {
          var q = delta
          var k = Base
          var done = false
          while (!done) {
            val t =
              if (k <= bias) TMin
              else if (k >= bias + TMax) TMax
              else k - bias
            if (q < t) {
              out.append(digit(q))
              done = true
            } else {
              out.append(digit(t + (q - t) % (Base - t)))
              q = (q - t) / (Base - t)
              k += Base
            }
          }
          bias = adapt(delta, handled + 1, handled == basic)
          delta = 0
          handled += 1
        }
        i += 1
      }

      delta += 1
      n += 1
    }

    out.toString
  }

  private def digit(d: Int): Char =
    if (d < 26) ('a' + d).toChar else ('0' + (d - 26)).toChar

  /** Bias adaptation, RFC 3492 section 6.1. */
  private def adapt(deltaIn: Int, numPoints: Int, firstTime: Boolean): Int = {
    var delta = if (firstTime) deltaIn / Damp else deltaIn / 2
    delta += delta / numPoints
    var k = 0
    while (delta > ((Base - TMin) * TMax) / 2) {
      delta /= Base - TMin
      k += Base
    }
    k + (((Base - TMin + 1) * delta) / (delta + Skew))
  }
}
