package com.zalochat.shared.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.mindrot.jbcrypt.BCrypt;

/** SHA-256 (checksum file) và BCrypt cost 12 (mật khẩu, OTP). */
public final class HashUtil {

  public static final int BCRYPT_COST = 12;

  private HashUtil() {}

  public static String sha256Hex(byte[] data) {
    return HexFormat.of().formatHex(sha256().digest(data));
  }

  /** Băm theo luồng bằng buffer cố định 64 KB — không đọc cả file vào RAM. */
  public static String sha256Hex(InputStream in) throws IOException {
    MessageDigest md = sha256();
    byte[] buf = new byte[65536];
    for (int n; (n = in.read(buf)) != -1; ) {
      md.update(buf, 0, n);
    }
    return HexFormat.of().formatHex(md.digest());
  }

  public static String hmacSha256Hex(byte[] key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e); // HmacSHA256 luôn có trong JRE
    }
  }

  public static String bcryptHash(String plain) {
    return BCrypt.hashpw(plain, BCrypt.gensalt(BCRYPT_COST));
  }

  /** false nếu sai hoặc hash hỏng. */
  public static boolean bcryptVerify(String plain, String hash) {
    try {
      return BCrypt.checkpw(plain, hash);
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e); // SHA-256 luôn có trong JRE
    }
  }
}
