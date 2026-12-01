import java.io.InputStream;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.jar.JarFile;

// JAR verification checks content digests on read; explicitly reject unsigned
// payload entries and require the leaf certificate of the configured signer.
class VerifySignedBundle {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid bundle verification arguments");
        }
        var names = new HashSet<String>();
        int payload = 0;
        try (var jar = new JarFile(Path.of(args[0]).toFile(), true)) {
            if (jar.getManifest() == null || jar.getJarEntry("base/manifest/AndroidManifest.xml") == null) {
                throw new SecurityException("Bundle manifest missing");
            }
            var entries = jar.entries();
            byte[] buffer = new byte[65536];
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!names.add(entry.getName())) throw new SecurityException("Duplicate bundle entry");
                if (entry.isDirectory()) continue;
                String name = entry.getName().toUpperCase(Locale.ROOT);
                if (name.equals("META-INF/MANIFEST.MF") ||
                    name.matches("META-INF/[A-Z0-9_-]+\\.(SF|RSA|DSA|EC)")) continue;
                try (InputStream in = jar.getInputStream(entry)) {
                    while (in.read(buffer) != -1) { /* trigger signature verification */ }
                }
                CodeSigner[] signers = entry.getCodeSigners();
                if (signers == null || signers.length != 1) throw new SecurityException("Unsigned or multi-signer bundle payload");
                byte[] leaf = signers[0].getSignerCertPath().getCertificates().get(0).getEncoded();
                String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf));
                if (!digest.equals(args[1])) throw new SecurityException("Bundle signer mismatch");
                payload++;
            }
        }
        if (payload == 0) throw new SecurityException("Empty signed bundle");
        System.out.println("PASS: signed bundle payload and certificate");
    }
}
