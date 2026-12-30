package com.andrea.rxhome;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Signs a Tizen web app (.wgt) as Tizen Studio does (W3C widget signatures), so a TV in Developer mode takes it:
 * first the author (author-signature.xml, over the app's files), then the distributor (signature1.xml, over those
 * and the author's signature). The keys are res/raw/tizen_*.pem: the distributor ones are the Tizen SDK's public
 * ones, the same for everyone; the author is RxFilms' own, and must stay the same or a TV refuses its updates.
 */
final class TizenSign {

    /** A private key and its certificates, own first, from one PEM file. */
    static final class Signer {
        final PrivateKey key;
        final List<String> certs = new ArrayList<>(); // base64

        Signer(String pem) {
            PrivateKey k = null;
            Matcher m = Pattern.compile("-----BEGIN ([A-Z ]+)-----([^-]+)-----END").matcher(pem);
            try {
                while (m.find()) {
                    if (m.group(1).equals("CERTIFICATE")) certs.add(m.group(2).trim());
                    else k = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(m.group(2))));
                }
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
            key = k;
        }
    }

    // Digests of the <Object Id="prop"> block below (canonical form): it only differs by role, so they're constants.
    private static final String AUTHOR_PROP = "lpo8tUDs054eLlBQXiDPVDVKfw30ZZdtkRs1jd7H5K8=",
        DISTRIBUTOR_PROP = "u/jU3U4Zm5ihTMSjKGlGYbWzDfRkGphPPHx3gJIYEJ4=";

    private TizenSign() {}

    static void sign(File wgt, File to, Signer author, Signer distributor) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        try (ZipInputStream z = new ZipInputStream(new FileInputStream(wgt))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                if (!e.isDirectory() && !e.getName().matches("author-signature\\.xml|signature\\d+\\.xml")) files.put(e.getName(), read(z));
            }
        }
        if (!files.containsKey("config.xml")) throw new IOException("the download isn't a Samsung TV app");
        files.put("author-signature.xml", signature(files, "AuthorSignature", "author", AUTHOR_PROP, author));
        files.put("signature1.xml", signature(files, "DistributorSignature", "distributor", DISTRIBUTOR_PROP, distributor));
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(to))) {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                z.putNextEntry(new ZipEntry(f.getKey()));
                z.write(f.getValue());
                z.closeEntry();
            }
        }
    }

    private static byte[] signature(Map<String, byte[]> files, String id, String role, String prop, Signer by) throws IOException {
        try {
            StringBuilder refs = new StringBuilder();
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                // As JavaScript's encodeURIComponent, which Samsung's tools use ("/" too).
                String uri = java.net.URLEncoder.encode(f.getKey(), "UTF-8").replace("+", "%20").replace("%21", "!")
                    .replace("%27", "'").replace("%28", "(").replace("%29", ")").replace("%7E", "~");
                refs.append(reference(uri, "", base64(MessageDigest.getInstance("SHA-256").digest(f.getValue()))));
            }
            refs.append(reference("#prop", "<Transforms>\n<Transform Algorithm=\"http://www.w3.org/2006/12/xml-c14n11\"></Transform>\n</Transforms>\n", prop));
            String info = ">\n<CanonicalizationMethod Algorithm=\"http://www.w3.org/2001/10/xml-exc-c14n#\"></CanonicalizationMethod>\n"
                + "<SignatureMethod Algorithm=\"http://www.w3.org/2001/04/xmldsig-more#rsa-sha256\"></SignatureMethod>\n" + refs + "</SignedInfo>";
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initSign(by.key);
            // Its canonical form: written canonical already, it only gains the namespace it inherits.
            s.update(("<SignedInfo xmlns=\"http://www.w3.org/2000/09/xmldsig#\"" + info).getBytes(StandardCharsets.UTF_8));
            StringBuilder x = new StringBuilder("<Signature xmlns=\"http://www.w3.org/2000/09/xmldsig#\" Id=\"" + id + "\">\n<SignedInfo" + info
                + "\n<SignatureValue>" + base64(s.sign()) + "</SignatureValue><KeyInfo><X509Data>\n");
            for (String c : by.certs) x.append("<X509Certificate>").append(c).append("</X509Certificate>\n");
            x.append("</X509Data>\n</KeyInfo>\n<Object Id=\"prop\"><SignatureProperties xmlns:dsp=\"http://www.w3.org/2009/xmldsig-properties\">")
                .append(property(id, "profile", "<dsp:Profile URI=\"http://www.w3.org/ns/widgets-digsig#profile\"></dsp:Profile>"))
                .append(property(id, "role", "<dsp:Role URI=\"http://www.w3.org/ns/widgets-digsig#role-" + role + "\"></dsp:Role>"))
                .append(property(id, "identifier", "<dsp:Identifier></dsp:Identifier>"))
                .append("</SignatureProperties></Object>\n</Signature>\n");
            return x.toString().getBytes(StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private static String reference(String uri, String transforms, String digest) {
        return "<Reference URI=\"" + uri + "\">\n" + transforms + "<DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha256\"></DigestMethod>\n"
            + "<DigestValue>" + digest + "</DigestValue>\n</Reference>\n";
    }

    private static String property(String target, String id, String content) {
        return "<SignatureProperty Id=\"" + id + "\" Target=\"#" + target + "\">" + content + "</SignatureProperty>";
    }

    private static String base64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        return out.toByteArray();
    }
}
