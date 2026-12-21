package dev.miuin.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Companion package/signature pinning for the preview03 local test certificate.
 *
 * <p>The expected certificate SHA-256 fingerprint is public information and must match both
 * packages' shared signing key. This trust root is independent of the manifest signature
 * permission so install order cannot weaken authentication.
 */
final class SignatureTrust {

    /** Lowercase hex SHA-256 of the shared preview03 local test signing certificate. */
    static final String EXPECTED_CERT_SHA256 =
            "b2a26d00e08ba1f91624e08512b0e57996c181ce5157795bda6081352034c3de";

    private SignatureTrust() {
    }

    static boolean isPackageSignedWithAnchor(Context context, String packageName) {
        if (context == null || packageName == null) {
            return false;
        }
        PackageManager pm = context.getPackageManager();
        if (pm == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
                if (info == null || info.signingInfo == null) {
                    return false;
                }
                if (info.signingInfo.hasMultipleSigners()) {
                    return false;
                }
                Signature[] signers = info.signingInfo.getApkContentsSigners();
                if (signers == null || signers.length != 1) {
                    return false;
                }
                return signatureMatches(signers[0]);
            } else {
                @SuppressWarnings("deprecation")
                PackageInfo info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
                if (info == null) {
                    return false;
                }
                @SuppressWarnings("deprecation")
                Signature[] signers = info.signatures;
                if (signers == null || signers.length != 1) {
                    return false;
                }
                return signatureMatches(signers[0]);
            }
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean signatureMatches(Signature signature) {
        if (signature == null) {
            return false;
        }
        byte[] expected = hexToBytes(EXPECTED_CERT_SHA256);
        if (expected == null) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray());
            return MessageDigest.isEqual(expected, digest);
        } catch (NoSuchAlgorithmException e) {
            return false;
        }
    }

    static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            return null;
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
