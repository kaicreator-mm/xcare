import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 采集插件的打包与签名工具(单文件,用 JDK 17 直接运行,不需要编译):
 *
 *   java tools/PluginTool.java keygen <目录>
 *       生成 EC P-256 密钥对:<目录>/plugin-signing.key(PKCS#8 私钥,务必离线备份、不要进仓库)
 *                               <目录>/plugin-signing.pub (X.509 公钥) 与 plugin-signing.pub.hex(给宿主内置)
 *   java tools/PluginTool.java pack <插件apk> <插件名> <版本号> <采集器类名,逗号分隔> <输出.spk> <私钥文件>
 *       从 AGP 构建出的插件 APK 里取出全部 classes*.dex,连同清单一起签名,打成插件包。
 *
 * 插件包是 ZIP:plugin.json(清单) + classes*.dex(代码) + plugin.sig(ECDSA 签名)。
 * 宿主验签通过后把这个 ZIP 整个交给 DexClassLoader 加载。验不过不加载——这是插件静默下发的安全底线。
 */
public class PluginTool {

    public static final int CONTRACT_VERSION = 1;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("用法: keygen <目录> | pack <apk> <名> <版本> <采集器类> <输出.spk> <私钥> | pubhex <公钥文件>");
            System.exit(2);
        }
        switch (args[0]) {
            case "keygen":
                keygen(Path.of(args[1]));
                return;
            case "pack":
                pack(args);
                return;
            case "pubhex":
                System.out.println(hex(Files.readAllBytes(Path.of(args[1]))));
                return;
            default:
                System.err.println("未知命令: " + args[0]);
                System.exit(2);
        }
    }

    private static void keygen(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path keyFile = dir.resolve("plugin-signing.key");
        Path pubFile = dir.resolve("plugin-signing.pub");
        Path hexFile = dir.resolve("plugin-signing.pub.hex");
        if (Files.exists(keyFile)) {
            System.out.println("已存在,不覆盖: " + keyFile + "  (重新生成会让所有已装宿主拒绝新插件)");
            return;
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair pair = generator.generateKeyPair();
        Files.write(keyFile, pair.getPrivate().getEncoded());
        Files.write(pubFile, pair.getPublic().getEncoded());
        Files.writeString(hexFile, hex(pair.getPublic().getEncoded()) + "\n");
        keyFile.toFile().setReadable(false, false);
        keyFile.toFile().setReadable(true, true);
        System.out.println("私钥: " + keyFile);
        System.out.println("公钥: " + pubFile);
        System.out.println("公钥(hex,宿主内置): " + hexFile);
    }

    private static void pack(String[] a) throws Exception {
        if (a.length != 7) {
            System.err.println("pack 需要 6 个参数: <apk> <名> <版本> <采集器类> <输出.spk> <私钥>");
            System.exit(2);
        }
        // AGP 构建出的 APK 里 DEX 可能被拆成多个(classes.dex、classes2.dex…),一个都不能漏
        List<String> dexNames = new ArrayList<>();
        Map<String, byte[]> dexes = new HashMap<>();
        try (ZipFile apk = new ZipFile(a[1])) {
            for (var entries = apk.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (entry.getName().matches("classes[0-9]*\\.dex")) {
                    try (var in = apk.getInputStream(entry)) {
                        dexes.put(entry.getName(), in.readAllBytes());
                    }
                    dexNames.add(entry.getName());
                }
            }
        }
        if (dexNames.isEmpty()) throw new IllegalStateException("APK 里没有 classes.dex: " + a[1]);
        Collections.sort(dexNames);
        int dexBytes = 0;
        for (String n : dexNames) dexBytes += dexes.get(n).length;
        StringBuilder collectors = new StringBuilder();
        for (String cls : a[4].split(",")) {
            if (collectors.length() > 0) collectors.append(',');
            collectors.append('"').append(cls.trim()).append('"');
        }
        byte[] manifest = ("{\"name\":\"" + a[2] + "\",\"version\":" + Integer.parseInt(a[3])
                + ",\"contractVersion\":" + CONTRACT_VERSION + ",\"collectors\":[" + collectors + "]}")
                .getBytes("UTF-8");
        byte[] signature = sign(manifest, dexNames, dexes, Files.readAllBytes(Path.of(a[6])));
        Path out = Path.of(a[5]);
        Files.createDirectories(out.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
            put(zip, "plugin.json", manifest);
            for (String n : dexNames) put(zip, n, dexes.get(n));
            put(zip, "plugin.sig", signature);
        }
        System.out.println("已打包 " + a[2] + " v" + a[3] + " -> " + out + " (" + Files.size(out) + " 字节, " + dexNames.size() + " 个 dex 共 " + dexBytes + " 字节)");
    }

    /**
     * 签名对象是“清单 + 全部 DEX”的 SHA-256,与宿主 PluginSignature 的算法一致:
     * 依次喂入 plugin.json 的内容,然后按文件名排序,逐个喂入 DEX 的文件名(UTF-8)和内容。
     */
    static byte[] sign(byte[] manifest, List<String> dexNames, Map<String, byte[]> dexes, byte[] privateKey) throws Exception {
        java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
        sha.update(manifest);
        for (String name : dexNames) {
            sha.update(name.getBytes("UTF-8"));
            sha.update(dexes.get(name));
        }
        PrivateKey key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(privateKey));
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(sha.digest());
        return signer.sign();
    }

    private static void put(ZipOutputStream zip, String name, byte[] data) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
