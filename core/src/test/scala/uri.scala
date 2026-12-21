package dispatch.spec

import org.scalacheck._
import org.scalacheck.Prop._

object UriSpecification extends Properties("Uri") {
  /** java.net.URLDecoder should *NOT* be used for testing URI segment decoding
   *  because it implements completely different functionality: query parameter decoding
   */
  property("Encodes and decodes basic strings") = Prop.forAll { (path: String) =>
    !path.contains(":") ==> {
      new java.net.URI(dispatch.UriEncode.path(path)).getPath == path
    } // else Prop.throws(classOf[java.net.URISyntaxException])
  }

  /** if there is nothing to escape, encoder must return original reference */
  property("Does nothing if there's nothing eo encode") = Prop.forAll(Gen.choose(0,100)) { (n: Int) =>
    val path = "A" * n
    dispatch.UriEncode.path(path) eq path
  }

  property("Encodes emoji correctly") = forAll(Gen.const("unused")) { (sample: String) =>
    val path = "roma🇮🇹"
    new java.net.URI(dispatch.UriEncode.path(path)).getPath == (path)
  }

  /** A dot-segment would let a single appended segment escape its parent path:
   *  async-http-client resolves it when the URL is set, so `/ "users" / ".."`
   *  yields `/`. Every segment-appending verb must refuse one.
   */
  property("Rejects dot-segments appended as a path segment") = forAllNoShrink(Gen.oneOf(".", "..")) { (segment: String) =>
    val users = dispatch.host("api.example.com") / "users"
    Prop.throws(classOf[IllegalArgumentException])(users / segment) &&
    Prop.throws(classOf[IllegalArgumentException])(users.appendSegment(segment)) &&
    Prop.throws(classOf[IllegalArgumentException])(users /? Some(segment)) &&
    Prop.throws(classOf[IllegalArgumentException])(users.appendOptionalSegment(Some(segment)))
  }

  property("Accepts segments that contain dots but are not dot-segments") =
    forAll(Gen.oneOf("...", ".well-known", "..a", "a..", "file.txt", "1.0")) { (segment: String) =>
      (dispatch.host("api.example.com") / "users" / segment).url ?=
        s"http://api.example.com/users/$segment"
    }

  /** A host string must name exactly one host: URL metacharacters must not be
   *  able to change which authority the request targets (issue #248).
   */
  property("Rejects hosts containing URL authority metacharacters") =
    forAll(Gen.oneOf(
      "evil.com/.trusted.com",
      "evil.com#.trusted.com",
      "trusted.com@evil.com",
      "evil.com?query",
      "evil.com:8080@evil.com",
      "user:pass@host.com",
      "foo_bar.com",
      "a b.com",
      "a%2Fb.com",
      ""
    )) { (bad: String) =>
      Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.host(bad)) &&
      Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.host(bad, 8080)) &&
      Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.`:/`(bad))
    }

  property("Accepts plain, IDN, and IPv4 hosts unchanged") =
    forAll(Gen.oneOf(
      "api.example.com" -> "http://api.example.com/",
      "127.0.0.1" -> "http://127.0.0.1/",
      "i❤.ws" -> "http://xn--i-7iq.ws/", // emoji domain, see #231
      "🦖.ws" -> "http://xn--mt9h.ws/", // emoji assigned after Unicode 3.2
      "bücher.de" -> "http://xn--bcher-kva.de/",
      ("a" * 63 + ".com") -> ("http://" + "a" * 63 + ".com/")
    )) { case (input, expected) =>
      dispatch.host(input).url ?= expected
    }

  /** `host(...)` and `url(...)` share one conversion, so a name has the same
   *  ASCII form whichever way a request is built from it.
   */
  property("host() and url() agree on internationalized hosts") =
    forAll(Gen.oneOf(
      "i❤.ws", "bücher.de", "🦖.ws", "日本語.jp", "faß.de", "über.example", "BÜCHER.de"
    )) { (name: String) =>
      dispatch.host(name).url ?= dispatch.url(s"http://$name/").url
    }

  property("Rejects hosts with an over-long label") =
    forAll(Gen.oneOf(
      "a" * 64 + ".com",
      "ü" + "a" * 70 + ".com",
      "i❤" + "a" * 64 + ".ws"
    )) { (bad: String) =>
      Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.host(bad))
    }

  property("Accepts a bracketed IPv6 literal host with port") = {
    dispatch.host("[::1]", 8080).url ?= "http://[::1]:8080/"
  }

  /** `url(...)` used to pass the string straight to `java.net.URI`, which
   *  reads a non-ASCII host as a registry-based authority: `getHost` is null,
   *  `RawUri` dropped the host, and the request failed with "missing host"
   *  (issue #231). The host is converted to punycode now, and the rest of the
   *  URL is left as it was.
   */
  property("url() converts internationalized hosts to punycode") =
    forAll(Gen.oneOf(
      "https://i❤.ws/" -> "https://xn--i-7iq.ws/",
      "https://i❤.ws" -> "https://xn--i-7iq.ws",
      "https://i❤.ws./" -> "https://xn--i-7iq.ws./",
      "https://i❤.ws/a/b?q=1" -> "https://xn--i-7iq.ws/a/b?q=1",
      "http://i❤.ws:8080/x" -> "http://xn--i-7iq.ws:8080/x",
      "https://user:pass@i❤.ws:8443/a" -> "https://user:pass@xn--i-7iq.ws:8443/a",
      "https://www.münchen.de/straße" -> "https://www.xn--mnchen-3ya.de/stra%C3%9Fe",
      "https://BÜCHER.de/" -> "https://xn--bcher-kva.de/",
      "https://日本語.jp/パス" -> "https://xn--wgv71a119e.jp/%E3%83%91%E3%82%B9",
      // An emoji assigned after Unicode 3.2 is rejected by java.net.IDN
      // (IDNA2003) and is encoded directly instead.
      "https://🦖.ws/a" -> "https://xn--mt9h.ws/a",
      // Newer code points mixed with ones IDNA2003 does know.
      "https://bücher🦖.de/" -> "https://xn--bcher-kva46351g.de/",
      "https://i❤🦖.ws/" -> "https://xn--i-7iqs400r.ws/",
      // An emoji at either end doesn't make the hyphen next to it a leading
      // or trailing hyphen.
      "https://a-🦖.ws/" -> "https://xn--a--dx03a.ws/",
      "https://🦖-a.ws/" -> "https://xn---a-bx03a.ws/",
      // The fallback normalizes with NFKC, like nameprep does.
      "https://🦖①.ws/" -> "https://xn--1-yd5s.ws/",
      // A newer code point that normalizes to ordinary letters becomes them:
      // U+1F130 🄰 SQUARED LATIN CAPITAL LETTER A normalizes to "a".
      "https://🄰.ws/" -> "https://a.ws/"
    )) { case (input, expected) =>
      dispatch.url(input).url ?= expected
    }

  property("RawUri keeps the host of an internationalized URL") =
    forAll(Gen.oneOf(
      "https://i❤.ws/" -> "xn--i-7iq.ws",
      "http://🦖.ws/x" -> "xn--mt9h.ws",
      "https://BÜCHER.de/a" -> "xn--bcher-kva.de"
    )) { case (input, host) =>
      dispatch.RawUri(input).host ?= Some(host)
    }

  /** Only the host is rewritten: ASCII hosts, IPv6 literals, paths and queries
   *  come through `url(...)` exactly as they did before.
   */
  property("url() leaves ASCII hosts and the rest of the URL alone") =
    forAll(Gen.oneOf(
      "https://api.example.com/a/b?c=d" -> "https://api.example.com/a/b?c=d",
      "https://EXAMPLE.COM/A" -> "https://EXAMPLE.COM/A",
      "http://[::1]:8080/x" -> "http://[::1]:8080/x",
      "https://example.com/кот" -> "https://example.com/%D0%BA%D0%BE%D1%82",
      "https://example.com/i❤.ws" -> "https://example.com/i%E2%9D%A4.ws"
    )) { case (input, expected) =>
      dispatch.url(input).url ?= expected
    }

  /** A string with an internationalized label in it is still not a host name
   *  if it carries characters a host can't have; converting it must not turn
   *  it into some other host.
   */
  property("url() rejects internationalized hosts that are not host names") =
    forAll(Gen.oneOf(
      "http://a bücher.com/",
      "http://bü%2fcher.com/",
      "http://ü\u0000.com/"
    )) { (bad: String) =>
      // RawUri is evaluated when the request is materialized, not when the
      // Req is built.
      Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.url(bad).url)
    }

  property("Punycode encodes labels per RFC 3492") =
    forAll(Gen.oneOf(
      "i❤" -> "i-7iq",
      "bücher" -> "bcher-kva",
      "日本語" -> "wgv71a119e",
      "🦖" -> "mt9h",
      "你好世界" -> "rhq34a65tw32a"
    )) { case (label, encoded) =>
      dispatch.Punycode.encode(label) ?= encoded
    }

  /** IDNA treats U+3002, U+FF0E and U+FF61 as label separators. In the punycode
   *  fallback for code points newer than Unicode 3.2 a label written with one
   *  of them has to remain a label boundary, or the request would name a
   *  different host.
   */
  property("url() and host() split labels on IDNA's Unicode dots") =
    forAll(Gen.oneOf(
      "🦖。ws" -> "xn--mt9h.ws", // U+3002 ideographic full stop
      "🦖．ws" -> "xn--mt9h.ws", // U+FF0E fullwidth full stop
      "🦖｡ws" -> "xn--mt9h.ws", // U+FF61 halfwidth ideographic full stop
      "i❤。ws" -> "xn--i-7iq.ws",
      "bücher。de" -> "xn--bcher-kva.de"
    )) { case (name, ascii) =>
      (dispatch.host(name).url ?= s"http://$ascii/") &&
      (dispatch.url(s"http://$name/").url ?= s"http://$ascii/")
    }

  /** IDNA2003 refuses these labels. Supporting code points its tables never
   *  heard of must not turn any of them into an accepted host, so the rules
   *  java.net.IDN checks after its unassigned-code-point check (hyphens, the
   *  ACE prefix, prohibited code points, BiDi direction) still apply.
   */
  property("Rejects labels IDNA2003 refuses, with or without newer code points") =
    forAll(Gen.oneOf(
      "-bücher.de", "bücher-.de", // leading or trailing hyphen
      "-🦖.ws", "🦖-.ws", // ... next to a code point only the fallback knows
      "xn--bücher.de", "xn--🦖.ws", // ACE prefix on a label that isn't one
      "bü\u00a0cher.de", "🦖\u00a0ws", // no-break space
      "🔍\ufffd.ws", // replacement character
      "🦖\u00a8.ws", // diaeresis: IDNA2003 maps it to space + combining mark
      "🦖\u2100.ws", // account of: IDNA2003 maps it to "a/c"
      "🦖\u2135a.ws", // alef symbol: IDNA2003 maps it to a Hebrew letter
      "🦖\u0378.ws", // a code point no version of Unicode assigns
      "aא🦖.ws", "🦖אa.ws" // BiDi: right-to-left mixed with left-to-right
    )) { (bad: String) =>
      (Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.host(bad))) &&
      (Prop.throws(classOf[dispatch.InternationalDomainConversionException])(dispatch.url(s"http://$bad/").url))
    }

  /** Converting the host must not move the boundary between userinfo, host,
   *  port and path: the request still targets the host RFC 3986 puts after
   *  the last "@" before the path, just as it would for an ASCII host (the
   *  concern behind #248).
   */
  property("url() converts only the host, wherever RFC 3986 puts it") =
    forAll(Gen.oneOf(
      "http://evil.com:80@i❤.ws/" -> ("http://evil.com:80@" + "xn--i-7iq.ws/"),
      "http://i❤.ws/x@evil.com" -> "http://xn--i-7iq.ws/x@evil.com",
      "http://i❤.ws?next=http://evil.com/" -> "http://xn--i-7iq.ws?next=http://evil.com/"
    )) { case (input, expected) =>
      dispatch.url(input).url ?= expected
    }

  property("url() does not take internationalized userinfo for the host") = {
    val converted = dispatch.url("http://i❤.ws@evil.com/").url
    converted.endsWith("@evil.com/") && !converted.contains("xn--")
  }
}
