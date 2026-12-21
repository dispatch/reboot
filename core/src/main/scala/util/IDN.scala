package dispatch

import java.net.IDN
import java.lang.IllegalArgumentException
import java.text.Normalizer
import java.util.Locale

// This will be thrown if the conversion from an IDN domain to the pure-ascii form
// fails. Otherwise, the exception that is caused will be thrown.
case class InternationalDomainConversionException(
  message: String,
  cause: IllegalArgumentException
) extends Exception(message, cause)

object IDNDomainHelpers {

  /**
   * Convert a domain name to its pure-ASCII (punycode) form, rejecting any
   * input that is not exactly a host: URL metacharacters such as `/ ? # @ :`
   * must not be able to change which authority a request built from the result
   * targets.
   *
   * This is the same conversion [[urlWithAsciiHost]] applies to the host of a
   * URL, so `host(...)` and `url(...)` agree on every host name: `java.net.IDN`
   * per label with `USE_STD3_ASCII_RULES`, which rejects those characters, and
   * RFC 3492 punycode for labels IDNA2003 can't encode. As a belt-and-braces
   * check, the converted host is round-tripped through the multi-argument
   * `URI` constructor, whose host component cannot contain authority
   * metacharacters, and the parsed host must equal the converted one.
   *
   * Bracketed IPv6 literals (e.g. `[::1]`) are ASCII, so the conversion leaves
   * them alone; the URI round-trip still applies to them.
   */
  def safeConvert(domain: String): String = {
    val ascii = asciiHostName(domain)
    // IDN.toASCII used to enforce the 63 character label limit itself;
    // java.net.URI doesn't, so ASCII labels need it checked here.
    if (!ascii.split("\\.", -1).forall(_.length <= 63)) {
      throw InternationalDomainConversionException(
        s"Host label is too long: '$domain'",
        new IllegalArgumentException("label exceeds the 63 character limit")
      )
    }
    // The multi-argument constructor quotes illegal characters instead of
    // rejecting them, so re-parse and require the host to survive unchanged.
    // getHost is null when the authority was not parsed as a server-based
    // authority (e.g. underscores), which also fails the check below.
    val parsedHost =
      try {
        new java.net.URI("http", null, ascii.toLowerCase(java.util.Locale.ROOT), -1, "/", null, null).getHost
      } catch {
        case error: java.net.URISyntaxException => null
      }
    if (parsedHost == null || !parsedHost.equalsIgnoreCase(ascii)) {
      throw InternationalDomainConversionException(
        s"Not a valid host name: '$domain'",
        new IllegalArgumentException("host string would change the request authority")
      )
    }
    ascii
  }

  /**
   * Rewrite the host of a URL string into its pure-ASCII (punycode) form so
   * that the result can be handed to `java.net.URI`.
   *
   * `java.net.URI` only parses an ASCII host. For `https://i❤.ws/` it reads
   * the authority as registry-based, `getHost` returns null, and `RawUri`
   * silently dropped the host, so `url("https://i❤.ws/")` failed with
   * "missing host" (issue #231).
   *
   * Only the host is converted: the scheme, userinfo, port, path, query and
   * fragment are kept byte-for-byte as they were given, and a URL whose host
   * is already ASCII is returned unchanged.
   */
  def urlWithAsciiHost(url: String): String = {
    def authorityBounds: Option[(Int, Int)] = {
      val start =
        if (url.startsWith("//")) Some(2)
        else {
          val colon = url.indexOf(':')
          if (
            colon > 0 &&
            url.startsWith("//", colon + 1) &&
            isScheme(url.substring(0, colon))
          ) Some(colon + 3)
          else None
        }
      start.map { s =>
        val end = Seq('/', '?', '#')
          .map(c => url.indexOf(c.toInt, s))
          .filter(_ >= 0)
          .minOption
          .getOrElse(url.length)
        (s, end)
      }
    }

    authorityBounds match {
      case None => url
      case Some((start, end)) =>
        val authority = url.substring(start, end)
        // The last "@" splits userinfo from the host, as java.net.URI does.
        val at = authority.lastIndexOf('@')
        val userInfo = authority.substring(0, at + 1)
        val (host, port) = splitHostPort(authority.substring(at + 1))
        val asciiHost = asciiHostName(host)
        if (asciiHost == host) url
        else url.substring(0, start) + userInfo + asciiHost + port + url.substring(end)
    }
  }

  /**
   * Convert a host name to its ASCII form. ASCII labels are left as they are;
   * each internationalized label is converted on its own.
   */
  private[dispatch] def asciiHostName(host: String): String =
    if (host.forall(_ < 0x80)) host
    else withAsciiStops(host).split("\\.", -1).map(asciiLabel).mkString(".")

  /**
   * IDNA treats U+3002, U+FF0E and U+FF61 as label separators (RFC 3490
   * section 3.1) and `java.net.IDN` maps them to "." while preparing a name.
   * The punycode fallback doesn't run that preparation, so the mapping happens
   * here; otherwise a label boundary written with one of them would be encoded
   * into a single punycode label and name a different host.
   */
  private def withAsciiStops(host: String): String =
    if (!host.exists(isUnicodeStop)) host
    else host.map(c => if (isUnicodeStop(c)) '.' else c)

  private def isUnicodeStop(c: Char): Boolean =
    c == '\u3002' || c == '\uff0e' || c == '\uff61'

  private def asciiLabel(label: String): String =
    if (label.forall(_ < 0x80)) label
    else {
      try IDN.toASCII(label, IDN.USE_STD3_ASCII_RULES)
      catch {
        // IDNA2003's tables stop at Unicode 3.2, so java.net.IDN reports every
        // code point assigned since — most emoji, for instance — as
        // unassigned. Only that rejection is answered by the punycode fallback
        // below; everything else java.net.IDN refuses (STD3 rules, hyphens,
        // BiDi, the ACE prefix, length) stays refused.
        case error: IllegalArgumentException if onlyUnassigned(error) =>
          punycodeLabel(label, error)
        case error: IllegalArgumentException =>
          throw InternationalDomainConversionException(
            "Error converting domain name to ASCII",
            error
          )
      }
    }

  /**
   * Did `java.net.IDN` refuse the label for no reason other than holding code
   * points that were unassigned in Unicode 3.2? It reports those as the cause
   * of its `IllegalArgumentException`, and checks them before its other rules,
   * so a label can carry both an unknown code point and a rule violation. The
   * rules it never got to are applied by [[punycodeLabel]].
   */
  private def onlyUnassigned(error: IllegalArgumentException): Boolean =
    Option(error.getCause)
      .flatMap(cause => Option(cause.getMessage))
      .exists(_.startsWith("An unassigned code point was found in the input"))

  /**
   * Encode an internationalized label that IDNA2003 can't handle as punycode.
   *
   * IDNA2003 prepares a label before encoding it — normalizing, folding case
   * and mapping some characters away — and then checks it. Only its
   * unassigned-code-point check got to have a say in reaching here, so the
   * rest are checked here instead:
   *
   *  - every code point is put to `java.net.IDN` on its own. One it encodes
   *    stays in the label; one it reports unassigned, and that the JDK's
   *    Unicode tables assign, is a newer code point, which is what this
   *    fallback is for; one it refuses for any other reason — prohibited,
   *    or mapped to something a host name can't hold — refuses the label;
   *  - the code points IDNA2003 does know are then put to it together as a
   *    label, which has it apply its mapping, STD3, hyphen, ACE prefix and
   *    BiDi rules to all of them in context;
   *  - the newer code points, which IDNA2003 never sees, are checked by hand
   *    for direction (RFC 3454 section 6).
   *
   * The newer code points are not prepared at all, so the label is encoded as
   * it was written (NFKC normalized and lower cased) rather than as IDNA2003
   * would have mapped it: for the code points whose IDNA2003 case folding is
   * not plain lower casing — `ß`, which IDNA2003 maps to "ss", among them — a
   * label holding both kinds of code point keeps them as written. Reproducing
   * that folding would mean carrying IDNA2003's tables in this library.
   * A label whose newer code points normalize into code points IDNA2003 knows
   * (U+1F130 🄰 becomes "a") has no newer code point left and is handed to
   * `java.net.IDN` to encode.
   * Refusing a string that isn't a host name matters: converting it anyway
   * would target a host the caller didn't write.
   *
   * Punycode output is at least as long as its input, so a label of more than
   * 63 code points is refused before any encoding work happens.
   */
  private def punycodeLabel(label: String, cause: IllegalArgumentException): String = {
    val normalized =
      Normalizer.normalize(label, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
    val codePoints = normalized.codePoints().toArray

    def invalid =
      InternationalDomainConversionException(
        s"Not a valid host label: '$label'",
        cause
      )
    def tooLong =
      InternationalDomainConversionException(s"Host label is too long: '$label'", cause)

    if (codePoints.length > 63) throw tooLong
    if (!conformsToBidiRules(codePoints)) throw invalid
    // Boundary rules belong to the label as it was written: an emoji at either
    // end doesn't make the hyphen next to it a leading or trailing hyphen.
    if (
      normalized.startsWith("-") ||
      normalized.endsWith("-") ||
      normalized.startsWith("xn--") ||
      codePoints.exists(cp => cp < 0x80 && !isLabelChar(cp.toChar))
    ) throw invalid

    val known = new StringBuilder
    var newer = 0
    codePoints.foreach { cp =>
      if (cp < 0x80) known.append(cp.toChar)
      else idnaCodePoint(cp) match {
        case IdnaKnown => known.append(new String(Character.toChars(cp)))
        case IdnaUnassigned => newer += 1
        case IdnaRefused => throw invalid
      }
    }
    if (newer == 0) {
      // Normalizing turned the newer code points into code points IDNA2003
      // knows — U+1F130 SQUARED LATIN CAPITAL LETTER A becomes "a" — so
      // java.net.IDN can encode the label itself.
      try IDN.toASCII(normalized, IDN.USE_STD3_ASCII_RULES)
      catch { case _: IllegalArgumentException => throw invalid }
    } else {
      // What java.net.IDN knows of the label, validated as a label of its own
      // so that its rules see those code points in context. Hyphens that only
      // became leading or trailing once the newer code points were left out
      // aren't boundary hyphens of the label, so they come off for that check.
      var rest = known.toString
      if (!normalized.startsWith("-")) rest = rest.dropWhile(_ == '-')
      if (!normalized.endsWith("-")) rest = rest.reverse.dropWhile(_ == '-').reverse
      if (rest.nonEmpty) {
        try IDN.toASCII(rest, IDN.USE_STD3_ASCII_RULES)
        catch { case _: IllegalArgumentException => throw invalid }
      }

      val encoded = "xn--" + Punycode.encode(normalized)
      if (encoded.length > 63) throw tooLong
      encoded
    }
  }

  private def isLabelChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-'

  /** What IDNA2003 makes of a single code point on its own. */
  private sealed trait IdnaCodePoint
  /** A code point java.net.IDN encodes (or maps to something it encodes). */
  private case object IdnaKnown extends IdnaCodePoint
  /** A code point IDNA2003's Unicode 3.2 tables don't know yet. */
  private case object IdnaUnassigned extends IdnaCodePoint
  /** A code point IDNA2003 refuses: prohibited, or mapped to a bad character. */
  private case object IdnaRefused extends IdnaCodePoint

  private def idnaCodePoint(cp: Int): IdnaCodePoint =
    try {
      IDN.toASCII(new String(Character.toChars(cp)), IDN.USE_STD3_ASCII_RULES)
      IdnaKnown
    } catch {
      case error: IllegalArgumentException
          if onlyUnassigned(error) && Character.getType(cp) != Character.UNASSIGNED =>
        IdnaUnassigned
      case _: IllegalArgumentException => IdnaRefused
    }

  /** RFC 3454 section 6, the BiDi rule `java.net.IDN` applies while preparing
   *  a name: a label may not mix right-to-left with left-to-right characters,
   *  and one holding a right-to-left character has to start and end with one.
   */
  private def conformsToBidiRules(codePoints: Array[Int]): Boolean = {
    def isRandAL(direction: Byte): Boolean =
      direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
      direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
    val directions = codePoints.map(cp => Character.getDirectionality(cp))
    if (!directions.exists(isRandAL)) true
    else
      isRandAL(directions.head) &&
      isRandAL(directions.last) &&
      !directions.contains(Character.DIRECTIONALITY_LEFT_TO_RIGHT)
  }

  private def isScheme(candidate: String): Boolean = {
    def isAlpha(c: Char) = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
    def isDigit(c: Char) = c >= '0' && c <= '9'
    candidate.nonEmpty &&
      isAlpha(candidate.charAt(0)) &&
      candidate.forall(c => isAlpha(c) || isDigit(c) || c == '+' || c == '-' || c == '.')
  }

  /**
   * Split an authority's host and port. Bracketed IPv6 literals keep their
   * brackets and everything up to "]" is host.
   */
  private def splitHostPort(hostPort: String): (String, String) =
    if (hostPort.startsWith("[")) {
      val close = hostPort.indexOf(']')
      if (close < 0) (hostPort, "")
      else (hostPort.substring(0, close + 1), hostPort.substring(close + 1))
    } else {
      val colon = hostPort.indexOf(':')
      if (colon < 0) (hostPort, "")
      else (hostPort.substring(0, colon), hostPort.substring(colon))
    }

}
