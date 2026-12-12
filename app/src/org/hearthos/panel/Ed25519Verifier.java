package org.hearthos.panel;

import java.math.BigInteger;
import java.security.MessageDigest;

/**
 * Pure-Java RFC 8032 Ed25519 signature verifier for Android 7.0 (API 24).
 *
 * Hardened:
 *   - Strict canonical y < p and s < L checks
 *   - Rejects identity and all 8 small-order public keys ([8]A == identity)
 *   - Strict ASCII hexadecimal parsing in hexToBytes()
 */
public final class Ed25519Verifier {
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger I = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);
    private static final BigInteger BY = BigInteger.valueOf(4)
            .multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
    private static final BigInteger BX = recoverX(BY, false);
    private static final BigInteger[] BASE = {BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P)};
    private static final BigInteger[] IDENTITY = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO};

    private Ed25519Verifier() {}

    public static boolean verify(byte[] publicKey32, byte[] message, byte[] signature64) {
        if (publicKey32 == null || publicKey32.length != 32
                || message == null
                || signature64 == null || signature64.length != 64) {
            return false;
        }
        try {
            BigInteger[] aPoint = decodePoint(publicKey32);
            if (aPoint == null || isSmallOrder(aPoint)) return false;

            byte[] rBytes = new byte[32];
            byte[] sBytes = new byte[32];
            System.arraycopy(signature64, 0, rBytes, 0, 32);
            System.arraycopy(signature64, 32, sBytes, 0, 32);

            BigInteger[] rPoint = decodePoint(rBytes);
            if (rPoint == null) return false;

            BigInteger s = decodeLittleEndian(sBytes);
            if (s.compareTo(L) >= 0) return false;

            MessageDigest md = MessageDigest.getInstance("SHA-512");
            md.update(rBytes);
            md.update(publicKey32);
            md.update(message);
            BigInteger k = decodeLittleEndian(md.digest()).mod(L);

            BigInteger[] lhs = scalarMult(BASE, s);
            BigInteger[] rhs = pointAdd(rPoint, scalarMult(aPoint, k));
            return pointsEqual(lhs, rhs);
        } catch (Exception e) {
            return false;
        }
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) throw new IllegalArgumentException("Invalid hex length");
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = hexDigit(hex.charAt(2 * i));
            int lo = hexDigit(hex.charAt(2 * i + 1));
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("Invalid hex character");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static boolean isSmallOrder(BigInteger[] pt) {
        if (pointsEqual(pt, IDENTITY)) return true;
        BigInteger[] p2 = pointAdd(pt, pt);
        BigInteger[] p4 = pointAdd(p2, p2);
        BigInteger[] p8 = pointAdd(p4, p4);
        return pointsEqual(p8, IDENTITY);
    }

    private static BigInteger decodeLittleEndian(byte[] b) {
        byte[] rev = new byte[b.length + 1];
        for (int i = 0; i < b.length; i++) {
            rev[b.length - i] = b[i];
        }
        return new BigInteger(rev);
    }

    private static BigInteger recoverX(BigInteger y, boolean signBit) {
        if (y.compareTo(P) >= 0) return null;
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.pow(3).mod(P);
        BigInteger v7 = v3.multiply(v3).mod(P).multiply(v).mod(P);
        BigInteger x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8)), P))
                .mod(P);
        BigInteger vx2 = v.multiply(x).mod(P).multiply(x).mod(P);
        if (!vx2.equals(u)) {
            if (vx2.equals(u.negate().mod(P))) {
                x = x.multiply(I).mod(P);
            } else {
                return null;
            }
        }
        if (x.equals(BigInteger.ZERO) && signBit) return null;
        if (x.testBit(0) != signBit) {
            x = P.subtract(x).mod(P);
        }
        return x;
    }

    private static BigInteger[] decodePoint(byte[] enc) {
        byte[] copy = enc.clone();
        boolean signBit = (copy[31] & 0x80) != 0;
        copy[31] &= 0x7F;
        BigInteger y = decodeLittleEndian(copy);
        BigInteger x = recoverX(y, signBit);
        if (x == null) return null;
        return new BigInteger[]{x, y, BigInteger.ONE, x.multiply(y).mod(P)};
    }

    private static BigInteger[] pointAdd(BigInteger[] p1, BigInteger[] p2) {
        BigInteger a = p1[1].subtract(p1[0]).multiply(p2[1].subtract(p2[0])).mod(P);
        BigInteger b = p1[1].add(p1[0]).multiply(p2[1].add(p2[0])).mod(P);
        BigInteger c = BigInteger.valueOf(2).multiply(p1[3]).multiply(p2[3]).multiply(D).mod(P);
        BigInteger d = BigInteger.valueOf(2).multiply(p1[2]).multiply(p2[2]).mod(P);
        BigInteger e = b.subtract(a).mod(P);
        BigInteger f = d.subtract(c).mod(P);
        BigInteger g = d.add(c).mod(P);
        BigInteger h = b.add(a).mod(P);
        return new BigInteger[]{
                e.multiply(f).mod(P),
                g.multiply(h).mod(P),
                f.multiply(g).mod(P),
                e.multiply(h).mod(P)
        };
    }

    private static BigInteger[] scalarMult(BigInteger[] pt, BigInteger scalar) {
        BigInteger[] acc = IDENTITY;
        BigInteger[] addend = pt;
        for (int i = 0; i < scalar.bitLength(); i++) {
            if (scalar.testBit(i)) {
                acc = pointAdd(acc, addend);
            }
            addend = pointAdd(addend, addend);
        }
        return acc;
    }

    private static boolean pointsEqual(BigInteger[] p1, BigInteger[] p2) {
        return p1[0].multiply(p2[2]).mod(P).equals(p2[0].multiply(p1[2]).mod(P))
                && p1[1].multiply(p2[2]).mod(P).equals(p2[1].multiply(p1[2]).mod(P));
    }
}
