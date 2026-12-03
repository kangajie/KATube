package id.katube.core.util;

import java.io.UnsupportedEncodingException;
import java.math.BigInteger;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.util.Objects;

/**
 * Helper kompatibilitas JDK untuk API 26/27 (Android 8.0/8.1).
 * Dipanggil melalui transformasi bytecode pada compile-time untuk menggantikan overload JDK 10+
 * (URLEncoder/URLDecoder dengan Charset pada API 33, serta BigInteger.intValueExact pada API 31).
 */
public final class JdkBackportCompat {

    private JdkBackportCompat() {}

    public static String urlEncode(String s, Charset charset) {
        Objects.requireNonNull(charset, "charset");
        try {
            return URLEncoder.encode(s, charset.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static String urlDecode(String s, Charset charset) {
        Objects.requireNonNull(charset, "charset");
        try {
            return URLDecoder.decode(s, charset.name());
        } catch (UnsupportedEncodingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static int bigIntegerIntValueExact(BigInteger value) {
        if (value.bitLength() <= 31) {
            return value.intValue();
        }
        throw new ArithmeticException("BigInteger out of int range");
    }
}
