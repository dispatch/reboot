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
    else host.split("\\.", -1).map(asciiLabel).mkString(".")

  private def asciiLabel(label: String): String =
    if (label.forall(_ < 0x80)) label
    else {
      try IDN.toASCII(label, IDN.USE_STD3_ASCII_RULES)
      catch {
        // IDNA2003, which java.net.IDN implements, rejects any code point
        // that was unassigned in Unicode 3.2 — most emoji among them. Encode
        // such a label directly instead.
        case _: IllegalArgumentException => punycodeLabel(label)
      }
    }

  /**
   * Encode an internationalized label that IDNA2003 can't handle as punycode:
   * NFC-normalized and lower cased, then RFC 3492 encoded behind the "xn--"
   * prefix. Any ASCII character left in the label must be a host character,
   * so that a string that isn't a host name at all is rejected rather than
   * silently turned into a different one.
   */
  private def punycodeLabel(label: String): String = {
    val normalized =
      Normalizer.normalize(label, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)
    val ascii = normalized.filter(_ < 0x80)
    if (!ascii.forall(isLabelChar)) {
      throw InternationalDomainConversionException(
        s"Not a valid host label: '$label'",
        new IllegalArgumentException("label contains characters that are not valid in a host name")
      )
    }
    val encoded =
      if (ascii.length == normalized.length) normalized
      else "xn--" + Punycode.encode(normalized)
    if (encoded.length > 63) {
      throw InternationalDomainConversionException(
        s"Host label is too long: '$label'",
        new IllegalArgumentException("label exceeds the 63 character limit")
      )
    }
    encoded
  }

  private def isLabelChar(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-'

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
