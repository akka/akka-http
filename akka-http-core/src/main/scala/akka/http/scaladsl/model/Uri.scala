/*
 * Copyright (C) 2009-2025 Lightbend Inc. <https://akka.io>
 */

package akka.http.scaladsl.model

import language.implicitConversions
import java.net.{ Inet4Address, Inet6Address, InetAddress }
import java.lang.{ Iterable, StringBuilder => JStringBuilder }
import java.nio.charset.Charset

import scala.annotation.tailrec
import scala.collection.{ immutable, mutable }
import akka.annotation.DoNotInherit
import akka.parboiled2.{ CharPredicate, CharUtils, ParserInput }
import akka.http.ccompat.{ Builder, QuerySeqOptimized }
import akka.http.javadsl.{ model => jm }
import akka.http.impl.model.parser.UriParser
import akka.http.impl.model.parser.CharacterClasses._
import akka.http.impl.util._
import Uri._

/**
 * An immutable model of an internet URI as defined by https://tools.ietf.org/html/rfc3986.
 * All members of this class represent the *decoded* URI elements (i.e. without percent-encoding),
 * with the exception of 'rawQueryString': rawQueryString should be a string that only contains
 * characters permitted by https://tools.ietf.org/html/rfc3986#section-3.4, any other characters
 * must be percent-encoded (for example through UriParser.parseRawQueryString)
 */
@DoNotInherit
sealed abstract case class Uri(scheme: String, authority: Authority, path: Path, rawQueryString: Option[String],
                               fragment: Option[String]) {

  def isAbsolute: Boolean = !isRelative
  def isRelative: Boolean = scheme.isEmpty
  def isEmpty: Boolean

  /**
   * Parses the rawQueryString member into a Query instance.
   */
  def query(charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Query = rawQueryString match {
    case Some(q) => new UriParser(q, charset, mode).parseQuery()
    case None    => Query.Empty
  }

  /**
   * Returns the query part of the Uri in its decoded form.
   */
  def queryString(charset: Charset = UTF8): Option[String] = rawQueryString.map(s => decode(s, charset))

  /**
   * The effective port of this Uri given the currently set authority and scheme values.
   * If the authority has an explicitly set port (i.e. a non-zero port value) then this port
   * is the effective port. Otherwise the default port for the current scheme is returned.
   */
  def effectivePort: Int = if (authority.port != 0) authority.port else defaultPorts(scheme)

  /**
   * Returns a copy of this Uri with the given components.
   *
   * If you want to use the copy constructor to update the 'rawQueryString', it is up to you to
   * make sure the query string does not contain invalid characters. For this reason we
   * recommend using [[Uri#withRawQueryString()]] instead.
   */
  def copy(scheme: String = scheme, authority: Authority = authority, path: Path = path,
           rawQueryString: Option[String] = rawQueryString, fragment: Option[String] = fragment): Uri =
    Uri(scheme, authority, path, rawQueryString, fragment)

  /**
   * Returns a copy of this Uri with the given scheme. The `scheme` change of the Uri has the following
   * effect on the port value:
   *  - If the Uri has a non-default port for the scheme before the change this port will remain unchanged.
   *  - If the Uri has the default port for the scheme before the change it will have the default port for
   *    the '''new''' scheme after the change.
   */
  def withScheme(scheme: String): Uri = copy(scheme = scheme)

  /**
   * Returns a copy of this Uri with the given authority.
   */
  def withAuthority(authority: Authority): Uri = copy(authority = authority)

  /**
   * Returns a copy of this Uri with a Authority created using the given host, port and userinfo.
   */
  def withAuthority(host: Host, port: Int, userinfo: String = ""): Uri = copy(authority = Authority(host, port, userinfo))

  /**
   * Returns a copy of this Uri with a Authority created using the given host and port.
   */
  def withAuthority(host: String, port: Int): Uri = copy(authority = Authority(Host(host), port))

  /**
   * Returns a copy of this Uri with the given host.
   */
  def withHost(host: Host): Uri = copy(authority = authority.copy(host = host))

  /**
   * Returns a copy of this Uri with the given host.
   */
  def withHost(host: String): Uri = copy(authority = authority.copy(host = Host(host)))

  /**
   * Returns a copy of this Uri with the given port.
   */
  def withPort(port: Int): Uri = copy(authority = authority.copy(port = port))

  /**
   * Returns a copy of this Uri with the given path.
   */
  def withPath(path: Path): Uri = copy(path = path)

  /**
   * Returns a copy of this Uri with the given userinfo.
   */
  def withUserInfo(userinfo: String): Uri = copy(authority = authority.copy(userinfo = userinfo))

  /**
   * Returns a copy of this Uri with the given query.
   */
  def withQuery(query: Query): Uri =
    // Query.toString already renders a valid raw query string (only permitted characters, others
    // percent-encoded), so we can skip the re-parsing/re-validation that `copy` would otherwise do.
    Uri.createUnsafe(scheme, authority, path, if (query.isEmpty) None else Some(query.toString), fragment)

  /**
   * Returns a copy of this Uri with the given query string.
   *
   * Characters that are not within the range described at https://tools.ietf.org/html/rfc3986#section-3.4
   * should be percent-encoded. Characters that are in that range may or may not be percent-encoded,
   * and depending on how the query string is parsed this might be relevant: for example, when interpreting
   * the query string as 'key=value' pairs you could use the percent-encoded '=' ('%22) to include a '=' in a
   * key or value.
   *
   * When characters are encountered that are outside of the RFC3986 range they are automatically
   * percent-encoded, but be aware that relying on this is usually a programming error.
   */
  def withRawQueryString(rawQuery: String): Uri = withRawQueryString(rawQuery, Uri.ParsingMode.Relaxed)

  /**
   * Returns a copy of this Uri with the given query string.
   *
   * Characters that are not within the range described at https://tools.ietf.org/html/rfc3986#section-3.4
   * must be percent-encoded. Characters that are in that range may or may not be percent-encoded,
   * and depending on how the query string is parsed this might be relevant: for example, when interpreting
   * the query string as 'key=value' pairs you could use the percent-encoded '=' ('%22) to include a '=' in the
   * key or value.
   *
   * @param mode depending on the mode, characters outside of the range allowed by RFC3986 will
   *             either cause an `IllegalUriException` or be automatically percent-encoded. Be aware that relying
   *             on automatic percent-encoding is usually a programming error.
   */
  def withRawQueryString(rawQueryString: String, mode: Uri.ParsingMode): Uri =
    copy(rawQueryString = Some(new UriParser(rawQueryString, uriParsingMode = mode).parseRawQueryString()))

  /**
   * Returns a copy of this Uri with the given fragment.
   */
  def withFragment(fragment: String): Uri = copy(fragment = fragment.toOption)

  /**
   * Returns a new absolute Uri that is the result of the resolution process defined by
   * http://tools.ietf.org/html/rfc3986#section-5.2.2
   * The given base Uri must be absolute.
   */
  def resolvedAgainst(base: Uri): Uri =
    resolveUnsafe(scheme, authority.userinfo, authority.host, authority.port, path, rawQueryString, fragment, base)

  /**
   * Converts this URI to an "effective HTTP request URI" as defined by
   * http://tools.ietf.org/html/rfc7230#section-5.5
   */
  def toEffectiveHttpRequestUri(hostHeaderHost: Host, hostHeaderPort: Int, securedConnection: Boolean = false,
                                defaultAuthority: Authority = Authority.Empty): Uri =
    toEffectiveRequestUri(hostHeaderHost, hostHeaderPort, httpScheme(securedConnection), defaultAuthority)

  /**
   * Converts this URI to an "effective request URI" as defined by
   * http://tools.ietf.org/html/rfc7230#section-5.5
   */
  def toEffectiveRequestUri(hostHeaderHost: Host, hostHeaderPort: Int, defaultScheme: String,
                            defaultAuthority: Authority = Authority.Empty): Uri =
    effectiveRequestUri(scheme, authority.host, authority.port, path, rawQueryString, fragment, defaultScheme,
      hostHeaderHost, hostHeaderPort, defaultAuthority)

  /**
   * Converts this URI into a relative URI by keeping the path, query and fragment, but dropping the scheme and authority.
   */
  def toRelative =
    Uri(path = if (path.isEmpty) Uri.Path./ else path, queryString = rawQueryString, fragment = fragment)

  /**
   * Converts this URI into an HTTP request target "origin-form" as defined by
   * https://tools.ietf.org/html/rfc7230#section-5.3.
   *
   * Note that the resulting URI instance is not a valid RFC 3986 URI! (As it might
   * be a "relative" URI with a part component starting with a double slash.)
   */
  def toHttpRequestTargetOriginForm =
    create("", Authority.Empty, if (path.isEmpty) Uri.Path./ else path, rawQueryString, None)

  /**
   * Drops the fragment from this URI
   */
  def withoutFragment =
    copy(fragment = None)

  override def toString = UriRendering.UriRenderer.render(new StringRendering, this).get
}

object Uri {
  object Empty extends Uri("", Authority.Empty, Path.Empty, None, None) {
    def isEmpty = true
  }

  val / : Uri = "/"

  /**
   * Parses a valid URI string into a normalized URI reference as defined
   * by http://tools.ietf.org/html/rfc3986#section-4.1.
   * Percent-encoded octets are UTF-8 decoded.
   * Accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   */
  implicit def apply(input: String): Uri = apply(input: ParserInput, UTF8, Uri.ParsingMode.Relaxed)

  /**
   * Parses a valid URI string into a normalized URI reference as defined
   * by http://tools.ietf.org/html/rfc3986#section-4.1.
   * Percent-encoded octets are decoded using the given charset (where specified by the RFC).
   * Accepts unencoded visible 7-bit ASCII characters in addition to the rfc.
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   */
  def apply(input: ParserInput): Uri = apply(input, UTF8, Uri.ParsingMode.Relaxed)

  /**
   * Parses a valid URI string into a normalized URI reference as defined
   * by http://tools.ietf.org/html/rfc3986#section-4.1.
   * Percent-encoded octets are decoded using the given charset (where specified by the RFC).
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def apply(input: ParserInput, mode: Uri.ParsingMode): Uri = apply(input, UTF8, mode)

  /**
   * Parses a valid URI string into a normalized URI reference as defined
   * by http://tools.ietf.org/html/rfc3986#section-4.1.
   * Percent-encoded octets are decoded using the given charset (where specified by the RFC).
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def apply(input: ParserInput, charset: Charset, mode: Uri.ParsingMode): Uri =
    new UriParser(input, charset, mode).parseUriReference()

  /**
   * Creates a new Uri instance from the given components.
   * All components are verified and normalized except the authority which is kept as provided.
   * If the given combination of components does not constitute a valid URI as defined by
   * http://tools.ietf.org/html/rfc3986 the method throws an `IllegalUriException`.
   *
   * @param queryString percent-encoded query string. When characters are
   *                    encountered that are outside of the RFC3986 range they
   *                    are automatically percent-encoded
   */
  def apply(scheme: String = "", authority: Authority = Authority.Empty, path: Path = Path.Empty,
            queryString: Option[String] = None, fragment: Option[String] = None): Uri = {
    val p = verifyPath(path, scheme, authority.host)
    create(
      scheme = normalizeScheme(scheme),
      authority = authority,
      path = if (scheme.isEmpty) p else collapseDotSegments(p),
      queryString = queryString,
      fragment = fragment)
  }

  /**
   * Creates a new Uri instance from the given components.
   * All components are verified and normalized.
   * If the given combination of components does not constitute a valid URI as defined by
   * http://tools.ietf.org/html/rfc3986 the method throws an `IllegalUriException`.
   */
  def from(scheme: String = "", userinfo: String = "", host: String = "", port: Int = 0, path: String = "",
           queryString: Option[String] = None, fragment: Option[String] = None,
           mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri =
    apply(scheme, Authority(Host(host, UTF8, mode), normalizePort(port, scheme), userinfo), Path(path), queryString, fragment)

  /**
   * Parses a string into a normalized absolute URI as defined by http://tools.ietf.org/html/rfc3986#section-4.3.
   * Percent-encoded octets are decoded using the given charset (where specified by the RFC).
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def parseAbsolute(input: ParserInput, charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri =
    new UriParser(input, charset, mode).parseAbsoluteUri()

  /**
   * Parses a string into a normalized URI reference that is immediately resolved against the given base URI as
   * defined by http://tools.ietf.org/html/rfc3986#section-5.2.
   * Note that the given base Uri must be absolute (i.e. define a scheme).
   * Percent-encoded octets are decoded using the given charset (where specified by the RFC).
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def parseAndResolve(string: ParserInput, base: Uri, charset: Charset = UTF8,
                      mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri =
    new UriParser(string, charset, mode).parseAndResolveUriReference(base)

  /**
   * Parses the given string into an HTTP request target URI as defined by
   * http://tools.ietf.org/html/rfc7230#section-5.3.
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def parseHttpRequestTarget(requestTarget: ParserInput, charset: Charset = UTF8,
                             mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri =
    new UriParser(requestTarget, charset, mode).parseHttpRequestTarget()

  /**
   * Parses the given string as if it were the value of an HTTP/2 ":path" pseudo-header.
   * The result is a path and a query string as defined in
   * https://tools.ietf.org/html/rfc7540#section-8.1.2.3
   * If the given string is not a valid path or query string the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   * @return path and percent-encoded query string. When in in 'relaxed' mode, characters not permitted by https://tools.ietf.org/html/rfc3986#section-3.4
   *         are already automatically percent-encoded here
   */
  private[http] def parseHttp2PathPseudoHeader(headerValue: ParserInput, charset: Charset = UTF8,
                                               mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): (Uri.Path, Option[String]) =
    new UriParser(headerValue, charset, mode).parseHttp2PathPseudoHeader()

  /**
   * Parses the given string as if it were the value of an HTTP/2 ":authority" pseudo-header.
   * The result is an authority object.
   * https://tools.ietf.org/html/rfc7540#section-8.1.2.3
   * If the given string is not a valid path or query string the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  private[http] def parseHttp2AuthorityPseudoHeader(headerValue: ParserInput, charset: Charset = UTF8,
                                                    mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Uri.Authority =
    new UriParser(headerValue, charset, mode).parseHttp2AuthorityPseudoHeader()

  /**
   * Normalizes the given URI string by performing the following normalizations:
   *  - the `scheme` and `host` components are converted to lowercase
   *  - a potentially existing `port` component is removed if it matches one of the defined default ports for the scheme
   *  - percent-encoded octets are decoded if allowed, otherwise they are converted to uppercase hex notation
   *  - `.` and `..` path segments are resolved as far as possible
   *
   * If the given string is not a valid URI the method throws an `IllegalUriException`.
   *
   * @param mode if `Relaxed`, accepts unencoded visible 7-bit ASCII characters in addition to the RFC.
   */
  def normalize(uri: ParserInput, charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): String = {
    val parsed = apply(uri, charset, mode)
    val normalized = parsed.copy(authority = parsed.authority.normalizedFor(parsed.scheme))
    UriRendering.renderUri(new StringRendering, normalized, charset).get
  }

  /**
   * Converts a set of URI components to an "effective HTTP request URI" as defined by
   * http://tools.ietf.org/html/rfc7230#section-5.5.
   */
  def effectiveHttpRequestUri(scheme: String, host: Host, port: Int, path: Path, query: Option[String], fragment: Option[String],
                              securedConnection: Boolean, hostHeaderHost: Host, hostHeaderPort: Int,
                              defaultAuthority: Authority = Authority.Empty): Uri =
    effectiveRequestUri(scheme, host, port, path, query, fragment, httpScheme(securedConnection), hostHeaderHost,
      hostHeaderPort, defaultAuthority)

  /**
   * Converts a set of URI components to an "effective request URI" as defined by
   * http://tools.ietf.org/html/rfc7230#section-5.5.
   */
  def effectiveRequestUri(scheme: String, host: Host, port: Int, path: Path, query: Option[String], fragment: Option[String],
                          defaultScheme: String, hostHeaderHost: Host, hostHeaderPort: Int,
                          defaultAuthority: Authority = Authority.Empty): Uri = {
    var _scheme = scheme
    var _host = host
    var _port = port
    if (_scheme.isEmpty) {
      _scheme = defaultScheme
      if (_host.isEmpty) {
        if (hostHeaderHost.isEmpty) {
          _host = defaultAuthority.host
          _port = defaultAuthority.port
        } else {
          _host = hostHeaderHost
          _port = hostHeaderPort
        }
      }
    }
    create(_scheme, "", _host, _port, collapseDotSegments(path), query, fragment)
  }

  def httpScheme(securedConnection: Boolean = false) = if (securedConnection) "https" else "http"

  def websocketScheme(securedConnection: Boolean = false) = (if (securedConnection) "wss" else "ws")

  /**
   * @param port A port number that may be `0` to signal the default port of for scheme.
   *             In general what you want is not the value of this field but [[Uri.effectivePort]].
   * @param userinfo The percent decoded userinfo. According to https://tools.ietf.org/html/rfc3986#section-3.2.1
   *                 the "user:password" syntax is deprecated and implementations are encouraged to ignore any characters
   *                 after the colon (`:`). Therefore, it is not guaranteed that future versions of this class will
   *                 preserve full userinfo between parsing and rendering (even if it might do so right now).
   */
  final case class Authority(host: Host, port: Int = 0, userinfo: String = "") extends jm.Authority {
    def isEmpty = equals(Authority.Empty)
    def nonEmpty = !isEmpty
    def normalizedForHttp(encrypted: Boolean = false) =
      normalizedFor(httpScheme(encrypted))
    def normalizedFor(scheme: String): Authority = {
      val normalizedPort = normalizePort(port, scheme)
      if (normalizedPort == port) this else copy(port = normalizedPort)
    }
    override def toString = UriRendering.AuthorityRenderer.render(new StringRendering, this).get
  }
  object Authority {
    val Empty = Authority(Host.Empty)

    // FIXME: add test for this method
    def parse(authorityString: ParserInput, charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Authority =
      new UriParser(authorityString, charset, mode).parseAuthority()
  }

  sealed abstract class Host extends jm.Host {
    def address: String
    def isEmpty: Boolean
    def toOption: Option[NonEmptyHost]
    def inetAddresses: immutable.Seq[InetAddress]

    def equalsIgnoreCase(other: Host): Boolean
    override def toString = UriRendering.HostRenderer.render(new StringRendering, this).get

    // default implementations
    def isNamedHost: Boolean = false
    def isIPv6: Boolean = false
    def isIPv4: Boolean = false

    /** Java API */
    def getInetAddresses: Iterable[InetAddress] = {
      import akka.http.impl.util.JavaMapping.Implicits._
      inetAddresses.asJava
    }
  }
  object Host {
    case object Empty extends Host {
      def address: String = ""
      def isEmpty = true
      def toOption = None
      def inetAddresses: immutable.Seq[InetAddress] = Nil

      def equalsIgnoreCase(other: Host): Boolean = other eq this
    }
    def apply(string: String, charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Host =
      if (!string.isEmpty) new UriParser(string, UTF8, mode).parseHost() else Empty

    def apply(address: InetAddress): Host = address match {
      case ipv4: Inet4Address => apply(ipv4)
      case ipv6: Inet6Address => apply(ipv6)
      case _                  => throw new IllegalArgumentException(s"Unexpected address type(${address.getClass.getSimpleName}): $address")
    }
    def apply(address: Inet4Address): IPv4Host = IPv4Host(address.getAddress, address.getHostAddress)
    def apply(address: Inet6Address): IPv6Host = IPv6Host(address.getAddress, address.getHostAddress)
  }

  sealed abstract class NonEmptyHost extends Host {
    def isEmpty = false
    def toOption = Some(this)
  }
  final case class IPv4Host private[http] (bytes: immutable.Seq[Byte], address: String) extends NonEmptyHost {
    require(bytes.length == 4, "bytes array must have length 4")
    require(!address.isEmpty, "address must not be empty")
    def equalsIgnoreCase(other: Host): Boolean = other match {
      case IPv4Host(`bytes`, _) => true
      case _                    => false
    }

    override def isIPv4: Boolean = true
    def inetAddresses = immutable.Seq(InetAddress.getByAddress(bytes.toArray))
  }
  object IPv4Host {
    def apply(address: String): IPv4Host = apply(address.split('.').map(_.toInt.toByte))
    def apply(byte1: Byte, byte2: Byte, byte3: Byte, byte4: Byte): IPv4Host = apply(Array(byte1, byte2, byte3, byte4))
    def apply(bytes: Array[Byte]): IPv4Host = apply(bytes, bytes.map(_ & 0xFF).mkString("."))

    private[http] def apply(bytes: Array[Byte], address: String): IPv4Host = IPv4Host(immutable.Seq(bytes: _*), address)
  }
  final case class IPv6Host private (bytes: immutable.Seq[Byte], address: String) extends NonEmptyHost {
    require(bytes.length == 16, "bytes array must have length 16")
    require(!address.isEmpty, "address must not be empty")
    def equalsIgnoreCase(other: Host): Boolean = other match {
      case IPv6Host(`bytes`, _) => true
      case _                    => false
    }

    override def isIPv6: Boolean = true
    def inetAddresses = immutable.Seq(InetAddress.getByAddress(bytes.toArray))
  }
  object IPv6Host {
    def apply(bytes: Array[Byte]): IPv6Host = Host(InetAddress.getByAddress(bytes).asInstanceOf[Inet6Address])
    def apply(bytes: immutable.Seq[Byte]): IPv6Host = apply(bytes.toArray)

    private[http] def apply(bytes: String, address: String): IPv6Host = {
      import CharUtils.{ hexValue => hex }
      require(bytes.length == 32, "`bytes` must be a 32 character hex string")
      apply(bytes.toCharArray.grouped(2).map(s => (hex(s(0)) * 16 + hex(s(1))).toByte).toArray, address)
    }
    private[http] def apply(bytes: Array[Byte], address: String): IPv6Host = apply(immutable.Seq(bytes: _*), address)
  }
  final case class NamedHost(address: String) extends NonEmptyHost {
    def equalsIgnoreCase(other: Host): Boolean = other match {
      case NamedHost(otherAddress) => address equalsIgnoreCase otherAddress
      case _                       => false
    }

    override def isNamedHost: Boolean = true
    def inetAddresses = InetAddress.getAllByName(address).toList
  }

  sealed abstract class Path {
    type Head
    def isEmpty: Boolean
    def startsWithSlash: Boolean
    def startsWithSegment: Boolean
    def endsWithSlash: Boolean = {
      @tailrec def rec(path: Path): Boolean = path match {
        case Path.Empty             => false
        case Path.Slash(Path.Empty) => true
        case Path.Slash(tail)       => rec(tail)
        case Path.Segment(_, tail)  => rec(tail)
      }
      rec(this)
    }
    final def endsWith(suffix: String, ignoreTrailingSlash: Boolean = false): Boolean = {
      @tailrec def rec(path: Path, lastSegment: String = ""): Boolean =
        path match {
          case Path.Empty               => lastSegment.endsWith(suffix)
          case Path.Slash(Path.Empty)   => ignoreTrailingSlash && lastSegment.endsWith(suffix)
          case Path.Slash(tail)         => rec(tail, "")
          case Path.Segment(head, tail) => rec(tail, head)
        }
      rec(this)
    }
    def head: Head
    def tail: Path
    def length: Int
    def charCount: Int // count of decoded (!) chars, i.e. the ones contained directly in this high-level model
    def ::(c: Char): Path = { require(c == '/'); Path.Slash(this) }
    def ::(segment: String): Path
    def +(pathString: String): Path = this ++ Path(pathString)
    def ++(suffix: Path): Path
    def reverse: Path = reverseAndPrependTo(Path.Empty)
    def reverseAndPrependTo(prefix: Path): Path
    def /(segment: String): Path = this ++ Path.Slash(segment :: Path.Empty)

    /**
     * Appends two path segments while avoiding a double slash between them
     * Example:
     * - Path("abc") ?/ "def" returns Path("abc/def")
     * - Path("abc/") ?/ "def" returns Path("abc/def")
     * @param segment The path segment to be appended
     * @return The final concatenated path segment
     */
    def ?/(segment: String): Path = if (this.endsWithSlash) this + segment else this / segment

    def startsWith(that: Path): Boolean
    def dropChars(count: Int): Path
    override def toString = UriRendering.PathRenderer.render(new StringRendering, this).get
  }
  object Path {
    val SingleSlash = Slash(Empty)
    def / : Path = SingleSlash
    def /(path: Path): Path = Slash(path)
    def /(segment: String): Path = Slash(segment :: Empty)
    def apply(string: String, charset: Charset = UTF8): Path = {
      @tailrec def build(path: Path = Empty, ix: Int = string.length - 1, segmentEnd: Int = 0): Path =
        if (ix >= 0)
          if (string.charAt(ix) == '/')
            if (segmentEnd == 0) build(Slash(path), ix - 1, 0)
            else build(Slash(decode(string.substring(ix + 1, segmentEnd), charset) :: path), ix - 1, 0)
          else if (segmentEnd == 0) build(path, ix - 1, ix + 1)
          else build(path, ix - 1, segmentEnd)
        else if (segmentEnd == 0) path else decode(string.substring(0, segmentEnd), charset) :: path
      build()
    }
    def unapply(path: Path): Option[String] = Some(path.toString)
    def unapply(uri: Uri): Option[String] = unapply(uri.path)
    sealed abstract class SlashOrEmpty extends Path {
      def startsWithSegment = false
    }
    case object Empty extends SlashOrEmpty {
      type Head = Nothing
      def isEmpty = true
      def startsWithSlash = false
      def head: Head = throw new NoSuchElementException("head of empty path")
      def tail: Path = throw new UnsupportedOperationException("tail of empty path")
      def length = 0
      def charCount = 0
      def ::(segment: String) = if (segment.isEmpty) this else Segment(segment, this)
      def ++(suffix: Path) = suffix
      def reverseAndPrependTo(prefix: Path) = prefix
      def startsWith(that: Path): Boolean = that.isEmpty
      def dropChars(count: Int) = this
    }
    final case class Slash(tail: Path) extends SlashOrEmpty {
      type Head = Char
      def head = '/'
      def startsWithSlash = true
      def isEmpty = false
      def length: Int = lengthOf(this)
      def charCount: Int = charCountOf(this)
      def ::(segment: String) = if (segment.isEmpty) this else Segment(segment, this)
      def ++(suffix: Path) = Slash(if (suffix.isEmpty) tail else concat(tail, suffix))
      override def equals(that: Any): Boolean = that match {
        case p: Path => pathEquals(this, p)
        case _       => false
      }
      override def hashCode: Int = pathHash(this)
      def reverseAndPrependTo(prefix: Path) = reverseOnto(this, prefix)
      def startsWith(that: Path): Boolean = startsWithImpl(this, that)
      def dropChars(count: Int): Path = dropCharsImpl(this, count)
    }
    final case class Segment(head: String, tail: SlashOrEmpty) extends Path {
      if (head.isEmpty) throw new IllegalArgumentException("Path segment must not be empty")
      type Head = String
      def isEmpty = false
      def startsWithSlash = false
      def startsWithSegment = true
      def length: Int = lengthOf(this)
      def charCount: Int = charCountOf(this)
      def ::(segment: String) = if (segment.isEmpty) this else Segment(segment + head, tail)
      def ++(suffix: Path) = if (suffix.isEmpty) this else concat(this, suffix)
      override def equals(that: Any): Boolean = that match {
        case p: Path => pathEquals(this, p)
        case _       => false
      }
      override def hashCode: Int = pathHash(this)
      def reverseAndPrependTo(prefix: Path): Path = reverseOnto(this, prefix)
      def startsWith(that: Path): Boolean = startsWithImpl(this, that)
      def dropChars(count: Int): Path = dropCharsImpl(this, count)
    }
    @tailrec private def lengthOf(path: Path, acc: Int = 0): Int = path match {
      case Empty            => acc
      case Slash(tail)      => lengthOf(tail, acc + 1)
      case Segment(_, tail) => lengthOf(tail, acc + 1)
    }
    @tailrec private def charCountOf(path: Path, acc: Int = 0): Int = path match {
      case Empty               => acc
      case Slash(tail)         => charCountOf(tail, acc + 1)
      case Segment(head, tail) => charCountOf(tail, acc + head.length)
    }
    @tailrec private def reverseOnto(path: Path, prefix: Path): Path = path match {
      case Empty               => prefix
      case Slash(tail)         => reverseOnto(tail, Slash(prefix))
      case Segment(head, tail) => reverseOnto(tail, head :: prefix)
    }
    @tailrec private def pathEquals(a: Path, b: Path): Boolean =
      (a eq b) || (a match {
        case Slash(x) =>
          b match {
            case Slash(y) => pathEquals(x, y)
            case _        => false
          }
        case Segment(h1, x) =>
          b match {
            case Segment(h2, y) => h1 == h2 && pathEquals(x, y)
            case _              => false
          }
        case Empty => false
      })
    // Same value as the case class generated hashCode, computed without recursion.
    private def pathHash(path: Path): Int = {
      import scala.util.hashing.MurmurHash3.{ finalizeHash, mix, productSeed }
      val nodes = new Array[Path](lengthOf(path))
      @tailrec def fill(p: Path, i: Int): Unit = p match {
        case Empty => ()
        case Slash(t) =>
          nodes(i) = p
          fill(t, i + 1)
        case Segment(_, t) =>
          nodes(i) = p
          fill(t, i + 1)
      }
      fill(path, 0)
      var h = Empty.hashCode
      var i = nodes.length - 1
      while (i >= 0) {
        h = nodes(i) match {
          case Segment(head, _) => finalizeHash(mix(mix(mix(productSeed, "Segment".hashCode), head.##), h), 2)
          case _                => finalizeHash(mix(mix(productSeed, "Slash".hashCode), h), 1)
        }
        i -= 1
      }
      h
    }
    private def concat(path: Path, suffix: Path): Path = reverseOnto(reverseOnto(path, Empty), suffix)
    @tailrec private def startsWithImpl(path: Path, that: Path): Boolean = path match {
      case Slash(tail) => that.isEmpty || (that.startsWithSlash && startsWithImpl(tail, that.tail))
      case Segment(head, tail) =>
        that match {
          case Segment(`head`, t) => startsWithImpl(tail, t)
          case Segment(h, Empty)  => head.startsWith(h)
          case x                  => x.isEmpty
        }
      case Empty => that.isEmpty
    }
    @tailrec private def dropCharsImpl(path: Path, count: Int): Path = path match {
      case _ if count < 1 => path
      case Empty          => path
      case Slash(tail)    => dropCharsImpl(tail, count - 1)
      case Segment(head, tail) =>
        if (count >= head.length) dropCharsImpl(tail, count - head.length)
        else head.substring(count) :: tail
    }
    object ~ {
      def unapply(cons: Segment): Option[(String, Path)] = Some((cons.head, cons.tail))
      def unapply(cons: Slash): Option[(Char, Path)] = Some(('/', cons.tail))
    }
  }

  sealed abstract class Query extends QuerySeqOptimized {
    def key: String
    def value: String
    def +:(kvp: (String, String)) = Query.Cons(kvp._1, kvp._2, this)
    def get(key: String): Option[String] = {
      @tailrec def g(q: Query): Option[String] = if (q.isEmpty) None else if (q.key == key) Some(q.value) else g(q.tail)
      g(this)
    }
    def getOrElse(key: String, default: => String): String = {
      @tailrec def g(q: Query): String = if (q.isEmpty) default else if (q.key == key) q.value else g(q.tail)
      g(this)
    }
    def getAll(key: String): List[String] = {
      @tailrec def fetch(q: Query, result: List[String] = Nil): List[String] =
        if (q.isEmpty) result else fetch(q.tail, if (q.key == key) q.value :: result else result)
      fetch(this)
    }
    def toMap: Map[String, String] = {
      @tailrec def append(map: Map[String, String], q: Query): Map[String, String] =
        if (q.isEmpty) map else append(map.updated(q.key, q.value), q.tail)
      append(Map.empty, this)
    }

    /**
     * Returns this query as a map where keys can have multiple values. The parameter order is
     * preserved, so that the following query:
     *
     * {{{
     *   a=1&a=2&a=3&a=4&b=1
     * }}}
     *
     * Will return a map like:
     *
     * {{{
     *   "a" -> List(1, 2, 3, 4),
     *   "b" -> List(1)
     * }}}
     */
    def toMultiMap: Map[String, List[String]] = {
      @tailrec def append(map: Map[String, List[String]], q: Query): Map[String, List[String]] =
        if (q.isEmpty) map else append(map.updated(q.key, map.getOrElse(q.key, Nil) :+ q.value), q.tail)
      append(Map.empty, this)
    }
    override def toString = UriRendering.QueryRenderer.render(new StringRendering, this).get
  }
  object Query {
    /** A special empty String value which will be rendered without a '=' after the key. */
    val EmptyValue: String = new String(Array.empty[Char])

    /**
     * Parses the given String into a Query instance.
     * Note that this method will never return Query.Empty, even for the empty String.
     * Empty strings will be parsed to `("", "") +: Query.Empty`
     * If you want to allow for Query.Empty creation use the apply overload taking an `Option[String]`.
     */
    def apply(string: String): Query = apply(string: ParserInput, UTF8, Uri.ParsingMode.Relaxed)
    def apply(input: ParserInput, charset: Charset = UTF8, mode: Uri.ParsingMode = Uri.ParsingMode.Relaxed): Query =
      new UriParser(input, charset, mode).parseQuery()
    def apply(input: Option[String]): Query = apply(input, UTF8, Uri.ParsingMode.Relaxed)
    def apply(input: Option[String], charset: Charset, mode: Uri.ParsingMode): Query = input match {
      case None         => Query.Empty
      case Some(string) => apply(string, charset, mode)
    }
    def apply(params: (String, String)*): Query =
      params.foldRight(Query.Empty: Query) { case ((key, value), acc) => Cons(key, value, acc) }
    def apply(params: Map[String, String]): Query = apply(params.toSeq: _*)

    def newBuilder: mutable.Builder[(String, String), Query] = new Builder[(String, String), Query] {
      val b = mutable.ArrayBuffer.newBuilder[(String, String)]
      override def addOne(elem: (String, String)): this.type = { b += elem; this }
      def clear() = b.clear()
      def result() = {
        apply(b.result().toSeq: _*)
      }
    }

    case object Empty extends Query {
      def key = throw new NoSuchElementException("key of empty path")
      def value = throw new NoSuchElementException("value of empty path")
      override def isEmpty = true
      override def head = throw new NoSuchElementException("head of empty list")
      override def tail = throw new UnsupportedOperationException("tail of empty query")
    }
    final case class Cons(key: String, value: String, override val tail: Query) extends Query {
      override def isEmpty = false
      override def head = (key, value)
    }
  }

  private val defaultPorts: Map[String, Int] =
    Map("ftp" -> 21, "ssh" -> 22, "telnet" -> 23, "smtp" -> 25, "domain" -> 53, "tftp" -> 69, "http" -> 80, "ws" -> 80,
      "pop3" -> 110, "nntp" -> 119, "imap" -> 143, "snmp" -> 161, "ldap" -> 389, "https" -> 443, "wss" -> 443, "imaps" -> 993,
      "nfs" -> 2049).withDefaultValue(-1)

  sealed trait ParsingMode extends akka.http.javadsl.model.Uri.ParsingMode
  object ParsingMode {
    case object Strict extends ParsingMode
    case object Relaxed extends ParsingMode

    def apply(string: String): ParsingMode =
      string match {
        case "strict"  => Strict
        case "relaxed" => Relaxed
        case x         => throw new IllegalArgumentException(x + " is not a legal UriParsingMode")
      }
  }

  /**
   * https://tools.ietf.org/html/rfc3986#section-5.2.2
   *
   * 'Unsafe' in the sense that queryString validation must already have been done.
   *
   * @param query percent-encoded query string that must be guaranteed
   *                    not to contain invalid percent-encodings or characters not allowed by
   *                    the RFC.
   */
  private[http] def resolveUnsafe(scheme: String, userinfo: String, host: Host, port: Int, path: Path, query: Option[String],
                                  fragment: Option[String], base: Uri): Uri = {
    require(base.isAbsolute, "Resolution base Uri must be absolute")
    if (scheme.isEmpty)
      if (host.isEmpty)
        if (path.isEmpty) {
          createUnsafe(base.scheme, base.authority, base.path, query.orElse(base.rawQueryString), fragment)
        } else {
          // http://tools.ietf.org/html/rfc3986#section-5.2.3
          def mergePaths(base: Uri, path: Path): Path =
            if (!base.authority.isEmpty && base.path.isEmpty) Path.Slash(path)
            else {
              import Path._
              @tailrec def replaceLastSegment(p: Path, replacement: Path, reversedPrefix: Path = Path.Empty): Path = p match {
                case Path.Empty | Segment(_, Path.Empty) => reversedPrefix.reverseAndPrependTo(replacement)
                case Segment(string, tail)               => replaceLastSegment(tail, replacement, string :: reversedPrefix)
                case Slash(tail)                         => replaceLastSegment(tail, replacement, Slash(reversedPrefix))
              }
              replaceLastSegment(base.path, path)
            }
          val p = if (path.startsWithSlash) path else mergePaths(base, path)
          createUnsafe(base.scheme, base.authority, collapseDotSegments(p), query, fragment)
        }
      else createUnsafe(base.scheme, Authority(host, port, userinfo), collapseDotSegments(path), query, fragment)
    else createUnsafe(scheme, Authority(host, port, userinfo), collapseDotSegments(path), query, fragment)
  }

  private[http] def decode(string: String, charset: Charset): String = {
    val ix = string.indexOf('%')
    if (ix >= 0) decode(string, charset, ix)() else string
  }

  @tailrec
  private[http] def decode(string: String, charset: Charset, ix: Int)(sb: JStringBuilder = new JStringBuilder(string.length).append(string, 0, ix)): String =
    if (ix < string.length) string.charAt(ix) match {
      case '%' =>
        def intValueOfHexWord(i: Int) = {
          def intValueOfHexChar(j: Int) = {
            val c = string.charAt(j)
            if (HEXDIG(c)) CharUtils.hexValue(c)
            else fail("Illegal percent-encoding at pos " + j)
          }
          intValueOfHexChar(i) * 16 + intValueOfHexChar(i + 1)
        }

        var lastPercentSignIndexPlus3 = ix + 3
        while (lastPercentSignIndexPlus3 < string.length && string.charAt(lastPercentSignIndexPlus3) == '%')
          lastPercentSignIndexPlus3 += 3

        // check % and 2 HEX string at last %.
        if (string.length < lastPercentSignIndexPlus3) {
          fail("Illegal percent-encoding at pos " + (lastPercentSignIndexPlus3 - 3))
        }

        val bytesCount = (lastPercentSignIndexPlus3 - ix) / 3
        val bytes = new Array[Byte](bytesCount)

        @tailrec def decodeBytes(i: Int = 0, oredBytes: Int = 0): Int =
          if (i < bytesCount) {
            val byte = intValueOfHexWord(ix + 3 * i + 1)
            bytes(i) = byte.toByte
            decodeBytes(i + 1, oredBytes | byte)
          } else oredBytes

        // if we have only ASCII chars and the charset is ASCII compatible we don't need to involve it in decoding
        if (((decodeBytes() >> 7) == 0) && UriRendering.isAsciiCompatible(charset)) {
          @tailrec def appendBytes(i: Int = 0): Unit =
            if (i < bytesCount) { sb.append(bytes(i).toChar); appendBytes(i + 1) }
          appendBytes()
        } else sb.append(new String(bytes, charset))
        decode(string, charset, lastPercentSignIndexPlus3)(sb)

      case x => decode(string, charset, ix + 1)(sb.append(x))
    }
    else sb.toString

  private[http] def normalizeScheme(scheme: String): String = {
    @tailrec def verify(ix: Int = 0, allowed: CharPredicate = ALPHA, allLower: Boolean = true): Int =
      if (ix < scheme.length) {
        val c = scheme.charAt(ix)
        if (allowed(c)) verify(ix + 1, `scheme-char`, allLower && !UPPER_ALPHA(c)) else ix
      } else if (allLower) -1 else -2
    verify() match {
      case -2 => scheme.toRootLowerCase
      case -1 => scheme
      case ix => fail(s"Invalid URI scheme, unexpected character at pos $ix ('${scheme charAt ix}')")
    }
  }

  private[http] def normalizePort(port: Int, scheme: String): Int =
    if ((port >> 16) == 0)
      if (port != 0 && defaultPorts(scheme) == port) 0 else port
    else fail("Invalid port " + port)

  private[http] def verifyPath(path: Path, scheme: String, host: Host): Path = {
    if (host.isEmpty) {
      if (path.startsWithSlash && path.tail.startsWithSlash)
        fail("""The path of an URI without authority must not begin with "//"""")
    } else if (path.startsWithSegment)
      fail("The path of an URI containing an authority must either be empty or start with a '/' (slash) character")
    path
  }

  private[http] def collapseDotSegments(path: Path): Path = {
    import Path._
    @tailrec def hasDotOrDotDotSegment(p: Path): Boolean = p match {
      case Path.Empty => false
      case Path.Segment(".", _) | Path.Segment("..", _) => true
      case _ => hasDotOrDotDotSegment(p.tail)
    }
    // http://tools.ietf.org/html/rfc3986#section-5.2.4
    @tailrec def process(input: Path, output: Path = Path.Empty): Path = {
      input match {
        case Path.Empty                       => output.reverse
        case Segment("." | "..", Slash(tail)) => process(tail, output)
        case Slash(Segment(".", tail))        => process(if (tail.isEmpty) Path./ else tail, output)
        case Slash(Segment("..", tail)) => process(
          input = if (tail.isEmpty) Path./ else tail,
          output =
            if (output.startsWithSegment)
              if (output.tail.startsWithSlash) output.tail.tail else tail
            else output)
        case Segment("." | "..", tail) => process(tail, output)
        case Slash(tail)               => process(tail, Slash(output))
        case Segment(string, tail)     => process(tail, string :: output)
      }
    }
    if (hasDotOrDotDotSegment(path))
      if (path.startsWithSlash) process(path) else process(Slash(path)).tail
    else path
  }

  private[http] def fail(summary: String, detail: String = "") = throw IllegalUriException(summary, detail)

  /**
   * @param queryString percent-encoded query string. When characters are
   *                    encountered that are outside of the RFC3986 range they
   *                    are automatically percent-encoded
   */
  private[http] def create(scheme: String, userinfo: String, host: Host, port: Int, path: Path, queryString: Option[String],
                           fragment: Option[String]): Uri =
    create(scheme, Authority(host, port, userinfo), path, queryString, fragment)

  /**
   * @param queryString percent-encoded query string. When characters are
   *                    encountered that are outside of the RFC3986 range they
   *                    are automatically percent-encoded
   */
  private[http] def create(scheme: String, authority: Authority, path: Path, queryString: Option[String],
                           fragment: Option[String]): Uri =
    createUnsafe(scheme, authority, path, queryString.map(new UriParser(_).parseRawQueryString()), fragment)

  /**
   * 'Unsafe' in the sense that queryString validation must already have been done.
   *
   * @param queryString percent-encoded query string that must be guaranteed
   *                    not to contain invalid percent-encodings or characters not allowed by
   *                    the RFC.
   */
  private[http] def createUnsafe(scheme: String, authority: Authority, path: Path, queryString: Option[String],
                                 fragment: Option[String]): Uri =
    if (path.isEmpty && scheme.isEmpty && authority.isEmpty && queryString.isEmpty && fragment.isEmpty) Empty
    else new Uri(scheme, authority, path, queryString, fragment) { def isEmpty = false }
}

object UriRendering {
  implicit object HostRenderer extends Renderer[Host] {
    def render[R <: Rendering](r: R, value: Host): r.type = value match {
      case Host.Empty           => r
      case IPv4Host(_, address) => r ~~ address
      case IPv6Host(_, address) => r ~~ '[' ~~ address ~~ ']'
      case NamedHost(address)   => encode(r, address, UTF8, `reg-name-char`)
    }
  }
  implicit object AuthorityRenderer extends Renderer[Authority] {
    def render[R <: Rendering](r: R, value: Authority): r.type = renderAuthority(r, value, "", UTF8)
  }
  implicit object PathRenderer extends Renderer[Path] {
    def render[R <: Rendering](r: R, value: Path): r.type = renderPath(r, value, UTF8)
  }
  implicit object QueryRenderer extends Renderer[Query] {
    def render[R <: Rendering](r: R, value: Query): r.type = renderQuery(r, value, UTF8)
  }
  implicit object UriRenderer extends Renderer[Uri] {
    def render[R <: Rendering](r: R, value: Uri): r.type = renderUri(r, value, UTF8)
  }

  /**
   * Renders this Uri into the given Renderer as defined by http://tools.ietf.org/html/rfc3986.
   * All Uri components are encoded and joined as required by the spec. The given charset is used to
   * produce percent-encoded representations of potentially existing non-ASCII characters in the
   * different components.
   */
  def renderUri[R <: Rendering](r: R, value: Uri, charset: Charset): r.type = {
    renderUriWithoutFragment(r, value, charset)
    if (value.fragment.isDefined) encode(r ~~ '#', value.fragment.get, charset, `query-fragment-char`)
    r
  }

  /**
   * Renders this Uri (without the fragment component) into the given Renderer as defined by
   * http://tools.ietf.org/html/rfc3986.
   * All Uri components are encoded and joined as required by the spec. The given charset is used to
   * produce percent-encoded representations of potentially existing non-ASCII characters in the
   * different components.
   */
  def renderUriWithoutFragment[R <: Rendering](r: R, value: Uri, charset: Charset): r.type = {
    import value._
    if (isAbsolute) r ~~ scheme ~~ ':'
    if (authority.nonEmpty) r ~~ '/' ~~ '/'
    renderAuthority(r, authority, path, scheme, charset)
    renderPath(r, path, charset, encodeFirstSegmentColons = isRelative)
    rawQueryString.foreach(r ~~ '?' ~~ _)
    r
  }

  def renderAuthority[R <: Rendering](r: R, authority: Authority, scheme: String, charset: Charset): r.type =
    renderAuthority(r, authority, Path.Empty, scheme, charset)

  def renderAuthority[R <: Rendering](r: R, authority: Authority, path: Path, scheme: String, charset: Charset): r.type =
    if (authority.nonEmpty) {
      import authority._
      if (!userinfo.isEmpty) encode(r, userinfo, charset, `userinfo-char`) ~~ '@'
      r ~~ host
      if (port != 0) r ~~ ':' ~~ port else r
    } else scheme match {
      case "" | "mailto" => r
      case _             => if (path.isEmpty || path.startsWithSlash) r ~~ '/' ~~ '/' else r
    }

  @tailrec
  def renderPath[R <: Rendering](r: R, path: Path, charset: Charset, encodeFirstSegmentColons: Boolean = false): r.type =
    path match {
      case Path.Empty       => r
      case Path.Slash(tail) => renderPath(r ~~ '/', tail, charset, false)
      case Path.Segment(head, tail) =>
        val keep = if (encodeFirstSegmentColons) `pchar-base-nc` else `pchar-base`
        renderPath(encode(r, head, charset, keep), tail, charset, false)
    }

  def renderQuery[R <: Rendering](r: R, query: Query, charset: Charset,
                                  keep: CharPredicate = `strict-query-char-np`): r.type = {
    def enc(s: String): Unit = encode(r, s, charset, keep, replaceSpaces = true)
    @tailrec def append(q: Query): r.type =
      q match {
        case Query.Empty => r
        case Query.Cons(key, value, tail) =>
          if (q ne query) r ~~ '&'
          enc(key)
          if (value ne Query.EmptyValue) r ~~ '='
          enc(value)
          append(tail)
      }
    append(query)
  }

  private[http] def encode(r: Rendering, string: String, charset: Charset, keep: CharPredicate,
                           replaceSpaces: Boolean = false): r.type = {
    val asciiCompatible = isAsciiCompatible(charset)
    @tailrec def rec(ix: Int): r.type = {
      def appendEncoded(byte: Byte): Unit = r ~~ '%' ~~ CharUtils.upperHexDigit(byte >>> 4) ~~ CharUtils.upperHexDigit(byte)
      if (ix < string.length) {
        val charSize = string.charAt(ix) match {
          case c if keep(c)                     => { r ~~ c; 1 }
          case ' ' if replaceSpaces             => { r ~~ '+'; 1 }
          case c if c <= 127 && asciiCompatible => { appendEncoded(c.toByte); 1 }
          case c =>
            def append(s: String) = s.getBytes(charset).foreach(appendEncoded)
            if (Character.isHighSurrogate(c)) { append(new String(Array(string codePointAt ix), 0, 1)); 2 }
            else { append(c.toString); 1 }
        }
        rec(ix + charSize)
      } else r
    }
    rec(0)
  }

  private[http] def isAsciiCompatible(cs: Charset) = cs == UTF8 || cs == ISO88591 || cs == ASCII
}
