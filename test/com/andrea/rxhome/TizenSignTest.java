package com.andrea.rxhome;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.xml.crypto.OctetStreamData;
import javax.xml.crypto.URIDereferencer;
import javax.xml.crypto.dsig.XMLSignatureFactory;
import javax.xml.crypto.dsig.dom.DOMValidateContext;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

public class TizenSignTest {

    static TizenSign.Signer signer(String name) throws Exception {
        return new TizenSign.Signer(new String(Files.readAllBytes(Paths.get("res/raw/" + name + ".pem")), "UTF-8"));
    }

    /** Java's own XML signature check: every file's digest, the properties' and the signature. */
    static boolean valid(File wgt, String xml, X509Certificate by) throws Exception {
        try (ZipFile z = new ZipFile(wgt)) {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            Element sig = f.newDocumentBuilder().parse(z.getInputStream(z.getEntry(xml))).getDocumentElement();
            XMLSignatureFactory x = XMLSignatureFactory.getInstance("DOM");
            DOMValidateContext c = new DOMValidateContext(by.getPublicKey(), sig);
            c.setProperty("org.jcp.xml.dsig.secureValidation", false); // it allows 30 files at most
            c.setIdAttributeNS((Element) sig.getElementsByTagName("Object").item(0), null, "Id");
            URIDereferencer own = x.getURIDereferencer();
            c.setURIDereferencer((ref, ctx) -> {
                if (ref.getURI().startsWith("#")) return own.dereference(ref, ctx);
                try {
                    return new OctetStreamData(z.getInputStream(z.getEntry(URLDecoder.decode(ref.getURI(), "UTF-8"))));
                } catch (java.io.IOException e) {
                    throw new javax.xml.crypto.URIReferenceException(e);
                }
            });
            assert sig.getElementsByTagName("Reference").getLength() == (xml.startsWith("author") ? z.size() - 1 : z.size()) : xml;
            return x.unmarshalXMLSignature(c).validate(c);
        }
    }

    static void zip(File to, String[]... files) throws Exception {
        try (ZipOutputStream z = new ZipOutputStream(new java.io.FileOutputStream(to))) {
            for (String[] f : files) {
                z.putNextEntry(new ZipEntry(f[0]));
                z.write(f[1].getBytes("UTF-8"));
                z.closeEntry();
            }
        }
    }

    public static void main(String[] a) throws Exception {
        File in = File.createTempFile("app", ".wgt"), out = File.createTempFile("signed", ".wgt");
        in.deleteOnExit();
        out.deleteOnExit();
        zip(in, new String[] {"config.xml", "<widget/>"}, new String[] {"js/"  , ""}, new String[] {"js/a b (1)~é.js", "x"},
            new String[] {"signature1.xml", "an old one"});
        for (String author : new String[] {"tizen_author", "tizen_author_new"}) {
            for (String dist : new String[] {"tizen_public", "tizen_public_new"}) {
                TizenSign.Signer[] by = {signer(author), signer(dist)};
                TizenSign.sign(in, out, by[0], by[1]);
                assert Samsung.signed(out);
                for (int i = 0; i < 2; i++) {
                    X509Certificate[] chain = new X509Certificate[2];
                    for (int j = 0; j < 2; j++) {
                        chain[j] = (X509Certificate) CertificateFactory.getInstance("X.509")
                            .generateCertificate(new ByteArrayInputStream(Base64.getMimeDecoder().decode(by[i].certs.get(j))));
                    }
                    chain[0].verify(chain[1].getPublicKey());
                    assert valid(out, i == 0 ? "author-signature.xml" : "signature1.xml", chain[0]) : author + " " + dist + " " + i;
                }
            }
        }
        // Not an app: refused, not signed.
        zip(in, new String[] {"readme.txt", "x"});
        try {
            TizenSign.sign(in, out, signer("tizen_author"), signer("tizen_public"));
            assert false;
        } catch (java.io.IOException e) {
            assert e.getMessage().contains("isn't a Samsung TV app");
        }
    }
}
