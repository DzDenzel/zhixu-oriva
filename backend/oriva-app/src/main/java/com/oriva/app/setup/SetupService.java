package com.oriva.app.setup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.QRCodeWriter;
import com.oriva.account.service.AuthService;
import com.oriva.common.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
public class SetupService {
    private final JdbcTemplate jdbc;
    private final AuthService accounts;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String token;
    private final String pluginsOverride;
    private final InstanceIdentityService identityService;

    public SetupService(JdbcTemplate jdbc, AuthService accounts, ObjectMapper json,
            @Value("${oriva.deployment.enabled:false}") boolean enabled,
            @Value("${oriva.deployment.setup-token:}") String token,
            @Value("${oriva.deployment.public-plugins-catalog-url:}") String pluginsOverride) {
        this(jdbc, accounts, json, enabled, token, pluginsOverride, null);
    }

    @Autowired
    public SetupService(JdbcTemplate jdbc, AuthService accounts, ObjectMapper json,
            @Value("${oriva.deployment.enabled:false}") boolean enabled,
            @Value("${oriva.deployment.setup-token:}") String token,
            @Value("${oriva.deployment.public-plugins-catalog-url:}") String pluginsOverride,
            @Autowired(required = false) InstanceIdentityService identityService) {
        this.jdbc=jdbc; this.accounts=accounts; this.json=json; this.enabled=enabled;
        this.token=token; this.pluginsOverride=pluginsOverride; this.identityService=identityService;
        if (enabled && token.isBlank()) throw new IllegalStateException("部署模式需要配置初始化口令");
    }

    public Map<String,Object> state() {
        return jdbc.queryForMap("SELECT instance_id, initialized, instance_label FROM deployment_instance WHERE id = 1");
    }
    public boolean initialized(Map<String,Object> state) {
        Object value=state.get("initialized");
        return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue()!=0;
    }
    public boolean isDeploymentEnabled() {
        return enabled;
    }
    /** 部署模式且实例尚未初始化时返回 true，供 Web 数字站入口分流至 /setup。 */
    public boolean isSetupPending() {
        if (!enabled) return false;
        return !initialized(state());
    }
    public void requirePage() {
        requireEnabled();
        if (initialized(state())) throw failure(HttpStatus.GONE,"实例已初始化，请在 App 中连接并登录");
    }
    private void requireEnabled() {
        if (!enabled) throw failure(HttpStatus.NOT_FOUND,"此入口未启用");
    }

    public record SetupRequest(String setupToken,String instanceLabel,String account,String password,String accessUrl) {}
    public record SetupResult(Map<String,Object> connection,String qrDataUrl,String connectUri,String instanceId,String relocationPublicKey) {
        public SetupResult(Map<String,Object> connection,String qrDataUrl) {
            this(connection,qrDataUrl,null,null,null);
        }
        public SetupResult(Map<String,Object> connection,String qrDataUrl,String connectUri) {
            this(connection,qrDataUrl,connectUri,null,null);
        }
    }

    @Transactional
    public SetupResult initialize(SetupRequest request) {
        requireEnabled();
        // The lock and account write share the Spring datasource transaction. A failed commit rolls both back.
        var current=jdbc.queryForMap("SELECT instance_id, initialized FROM deployment_instance WHERE id = 1 FOR UPDATE");
        if (initialized(current)) throw failure(HttpStatus.CONFLICT,"实例已初始化，初始化口令已失效");
        if (request.setupToken()==null || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), request.setupToken().getBytes(StandardCharsets.UTF_8)))
            throw failure(HttpStatus.FORBIDDEN,"初始化口令不正确");
        String label=trimAppWhitespace(request.instanceLabel());
        if (label.isEmpty() || label.length()>80 || label.chars().anyMatch(Character::isISOControl))
            throw failure(HttpStatus.BAD_REQUEST,"实例名称需要 1—80 个字符");
        String account=trimAppWhitespace(request.account());
        boolean email=account.length()<=100 && account.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
        boolean phone=account.length()<=20 && account.matches("\\+?[0-9]{3,19}");
        if (!email && !phone) throw failure(HttpStatus.BAD_REQUEST,"请填写有效邮箱或手机号");
        String password=request.password();
        if (password==null || password.isBlank() || password.length()<8 || password.getBytes(StandardCharsets.UTF_8).length>72 || password.chars().anyMatch(Character::isISOControl))
            throw failure(HttpStatus.BAD_REQUEST,"密码需至少 8 个字符且不超过 72 个 UTF-8 字节");
        var connection=connection(label,request.accessUrl(),pluginsOverride);
        String connectUri=connectUri(label,request.accessUrl());
        String qr=qr(connectUri); // Generate before writes, so rendering failures never consume setup.
        Long owner;
        try { owner=accounts.createSetupOwner(account,password); }
        catch (BusinessException e) { throw failure(HttpStatus.BAD_REQUEST,"账号无法创建，请检查账号是否已存在"); }
        if (jdbc.update("UPDATE deployment_instance SET initialized = TRUE, instance_label = ?, owner_user_id = ?, initialized_at = CURRENT_TIMESTAMP WHERE id = 1 AND initialized = FALSE", label,owner)!=1)
            throw failure(HttpStatus.CONFLICT,"实例初始化状态已变化");
        String instanceId = current.get("instance_id") instanceof String s ? s : null;
        String relocationPublicKey = null;
        if (identityService != null) {
            var identity = identityService.ensureIdentity();
            instanceId = identity.instanceId();
            relocationPublicKey = identity.relocationPublicKey();
        }
        return new SetupResult(connection,qr,connectUri,instanceId,relocationPublicKey);
    }

    static String connectUri(String label,String accessUrl) {
        URI access=endpoint(accessUrl);
        String path=access.getRawPath();
        if (path!=null && !List.of("","/","/api/v1","/api/v1/").contains(path)) throw failure(HttpStatus.BAD_REQUEST,"访问地址请填写实例首页地址");
        String root=access.getScheme().toLowerCase(Locale.ROOT)+"://"+access.getRawAuthority();
        String cleanLabel=trimAppWhitespace(label);
        return "oriva://connect?url="+encodeUriComponent(root)+(cleanLabel.isEmpty()?"":"&name="+encodeUriComponent(cleanLabel));
    }

    static Map<String,Object> parseConnectUri(String rawUri,String override) {
        try {
            if (rawUri==null || rawUri.isBlank() || rawUri.length()>4096 || rawUri.chars().anyMatch(c->Character.isISOControl(c)||Character.isWhitespace(c))) {
                throw new IllegalArgumentException();
            }
            URI uri=new URI(rawUri);
            if (!"oriva".equalsIgnoreCase(uri.getScheme())
                    || !"connect".equalsIgnoreCase(uri.getRawAuthority())
                    || uri.getRawUserInfo()!=null
                    || uri.getPort()!=-1) {
                throw new IllegalArgumentException();
            }
            String rawPath=uri.getRawPath();
            if (rawPath!=null && !rawPath.isEmpty()) {
                throw new IllegalArgumentException();
            }
            if (uri.getRawFragment()!=null) {
                throw new IllegalArgumentException();
            }
            String rawQuery=uri.getRawQuery();
            if (rawQuery==null || rawQuery.isBlank()) {
                throw new IllegalArgumentException();
            }
            String url=null;
            String name=null;
            for (String part : rawQuery.split("&",-1)) {
                if (part.isEmpty()) throw new IllegalArgumentException();
                int eq=part.indexOf('=');
                if (eq<=0) throw new IllegalArgumentException();
                String key=URLDecoder.decode(part.substring(0,eq),StandardCharsets.UTF_8);
                String val=URLDecoder.decode(part.substring(eq+1),StandardCharsets.UTF_8);
                if (val.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
                if ("url".equals(key) || "u".equals(key)) {
                    if (url!=null) throw failure(HttpStatus.BAD_REQUEST,"紧凑连接 URI 包含重复的服务器地址参数");
                    url=val;
                } else if ("name".equals(key) || "n".equals(key)) {
                    if (name!=null) throw failure(HttpStatus.BAD_REQUEST,"紧凑连接 URI 包含重复的实例名称参数");
                    name=val;
                } else {
                    throw failure(HttpStatus.BAD_REQUEST,"紧凑连接 URI 包含不支持的参数");
                }
            }
            if (url==null || url.isBlank()) {
                throw failure(HttpStatus.BAD_REQUEST,"紧凑连接 URI 缺少服务器地址");
            }
            String label=trimAppWhitespace(name);
            if (label.length()>80) {
                throw failure(HttpStatus.BAD_REQUEST,"实例名称需要 1—80 个字符");
            }
            return connection(label.isEmpty()?"我的知序":label,url,override);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception ignored) {
            throw failure(HttpStatus.BAD_REQUEST,"紧凑连接 URI 无效");
        }
    }

    private static String encodeUriComponent(String value) {
        return URLEncoder.encode(value,StandardCharsets.UTF_8).replace("+","%20");
    }

    static Map<String,Object> connection(String label,String accessUrl,String override) {
        URI access=endpoint(accessUrl);
        String path=access.getRawPath();
        if (path!=null && !List.of("","/","/api/v1","/api/v1/").contains(path)) throw failure(HttpStatus.BAD_REQUEST,"访问地址请填写实例首页地址");
        String root=access.getScheme().toLowerCase(Locale.ROOT)+"://"+access.getRawAuthority();
        URI plugins=endpoint(override==null || override.isBlank() ? root+"/api/v1/plugins/catalog/" : override);
        boolean lan=isLanHost(access.getHost()) || isLanHost(plugins.getHost());
        var document=new LinkedHashMap<String,Object>();
        document.put("version",1); document.put("instanceLabel",label);
        document.put("apiBaseUrl",root+"/api/v1/");
        String prefix=plugins.toASCIIString();
        prefix=prefix.endsWith("/")?prefix:prefix+"/";
        if (prefix.length()>2048 || (root+"/api/v1/").length()>2048) throw failure(HttpStatus.BAD_REQUEST,"连接地址过长，请缩短地址后重试");
        document.put("pluginsCatalogUrl",prefix);
        document.put("lanAllowed",lan);
        return document;
    }
    /** Kotlin Char.isWhitespace (used by the App's trim) includes Unicode space characters. */
    private static String trimAppWhitespace(String value) {
        if (value==null) return "";
        int start=0;
        int end=value.length();
        while (start<end && isAppWhitespace(value.charAt(start))) start++;
        while (end>start && isAppWhitespace(value.charAt(end-1))) end--;
        return value.substring(start,end);
    }
    private static boolean isAppWhitespace(char value) {
        return Character.isWhitespace(value) || Character.isSpaceChar(value);
    }
    private static URI endpoint(String raw) {
        try {
            if (raw==null || raw.isBlank() || raw.length()>2048 || raw.chars().anyMatch(c->Character.isWhitespace(c)||Character.isISOControl(c)||c=='\\')) throw new IllegalArgumentException();
            URI uri=new URI(raw);
            if (uri.getHost()==null || uri.getHost().contains("%") || uri.getRawUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null || uri.getPort()==0 || uri.getPort()>65535) throw new IllegalArgumentException();
            String scheme=uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !(scheme.equals("http") && isLanHost(uri.getHost()))) throw new IllegalArgumentException();
            return uri;
        } catch (Exception e) { throw failure(HttpStatus.BAD_REQUEST,"访问地址无效：公网需 HTTPS，私网可使用 HTTP；地址不能包含凭据、查询或片段"); }
    }
    /**
     * 判断主机是否为局域网/本机私网地址（纯字面量语法解析，绝不触发 DNS 查询）：
     * <ol>
     *   <li>优先判定数值型 IPv4（点分十进制、单十进制无符号整数、单 0x 十六进制无符号整数）与 IPv6 字面量（含 ::ffff IPv4 映射），
     *       其余歧义或无法解析的数字形式一律拒绝；</li>
     *   <li>其次放行显式本地命名边界：{@code localhost}、{@code *.local}、{@code *.lan} 及含字母的非纯数字单标签内网短主机名（如 {@code nas}）。
     *       单标签短主机名仅作私网命名兼容假设，不用于公网跨站信任。</li>
     * </ol>
     */
    static boolean isLanHost(String input) {
        if (input==null || input.isBlank()) return false;
        String host=input.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) host=host.substring(1,host.length()-1);
        if (host.contains(":") || host.matches("[0-9.]+") || host.matches("(?:0x[0-9a-f]+)(?:\\.[0-9a-fx]+)*")) {
            return isLanNumericLiteral(host);
        }
        return host.equals("localhost")
                || host.endsWith(".local")
                || host.endsWith(".lan")
                || (!host.contains(".") && host.matches("[a-z0-9-]+") && host.chars().anyMatch(c -> c >= 'a' && c <= 'z'));
    }

    private static boolean isLanNumericLiteral(String host) {
        if (host.contains(":")) {
            byte[] v6=parseIpv6Literal(host);
            if (v6==null) return false;
            return isLanIpv6Bytes(v6);
        }
        byte[] v4=parseIpv4NumericLiteral(host);
        return v4!=null && isLanIpv4Bytes(v4);
    }

    private static byte[] parseIpv4NumericLiteral(String host) {
        if (host.startsWith("0x")) {
            String hex=host.substring(2);
            if (hex.isEmpty() || hex.length()>8 || !hex.matches("[0-9a-f]+")) return null;
            long val=Long.parseLong(hex,16);
            return uint32ToIpv4Bytes(val);
        }
        if (!host.contains(".")) {
            if (!host.matches("[0-9]{1,10}")) return null;
            if (host.length()>1 && host.startsWith("0")) return null;
            long val=Long.parseLong(host);
            if (val<0 || val>0xffffffffL) return null;
            return uint32ToIpv4Bytes(val);
        }
        return parseDottedDecimalIpv4(host);
    }

    private static byte[] parseDottedDecimalIpv4(String host) {
        String[] parts=host.split("\\.",-1);
        if (parts.length!=4) return null;
        byte[] out=new byte[4];
        for (int i=0;i<4;i++) {
            String p=parts[i];
            if (p.isEmpty() || p.length()>3 || !p.matches("[0-9]+")) return null;
            if (p.length()>1 && p.startsWith("0")) return null;
            int v=Integer.parseInt(p);
            if (v<0 || v>255) return null;
            out[i]=(byte)v;
        }
        return out;
    }

    private static byte[] uint32ToIpv4Bytes(long val) {
        return new byte[] {
                (byte)((val>>>24)&0xff),
                (byte)((val>>>16)&0xff),
                (byte)((val>>>8)&0xff),
                (byte)(val&0xff)
        };
    }

    private static byte[] parseIpv6Literal(String host) {
        int doubleColon=host.indexOf("::");
        if (doubleColon!=-1 && host.indexOf("::",doubleColon+2)!=-1) return null;
        String left=doubleColon==-1 ? host : host.substring(0,doubleColon);
        String right=doubleColon==-1 ? "" : host.substring(doubleColon+2);
        int[] head=parseIpv6Segments(left,doubleColon==-1);
        int[] tail=doubleColon==-1 ? new int[0] : parseIpv6Segments(right,true);
        if (head==null || tail==null) return null;
        if (doubleColon==-1 && (head.length!=8 && !hasTrailingIpv4(left,head.length))) return null;
        int totalGroups=head.length+tail.length;
        if (doubleColon==-1 ? totalGroups!=8 : totalGroups>=8) return null;
        byte[] out=new byte[16];
        int pos=0;
        for (int g : head) { out[pos++]=(byte)(g>>>8); out[pos++]=(byte)(g&0xff); }
        pos+=(8-totalGroups)*2;
        for (int g : tail) { out[pos++]=(byte)(g>>>8); out[pos++]=(byte)(g&0xff); }
        return out;
    }

    private static boolean hasTrailingIpv4(String s, int parsedGroups) {
        return s.contains(".") && parsedGroups==8;
    }

    private static int[] parseIpv6Segments(String part, boolean allowIpv4Tail) {
        if (part.isEmpty()) return new int[0];
        String[] tokens=part.split(":",-1);
        var groups=new java.util.ArrayList<Integer>(8);
        for (int i=0;i<tokens.length;i++) {
            String t=tokens[i];
            if (t.isEmpty()) return null;
            if (t.contains(".")) {
                if (!allowIpv4Tail || i!=tokens.length-1) return null;
                byte[] v4=parseDottedDecimalIpv4(t);
                if (v4==null) return null;
                groups.add(((v4[0]&0xff)<<8)|(v4[1]&0xff));
                groups.add(((v4[2]&0xff)<<8)|(v4[3]&0xff));
            } else {
                if (t.length()>4 || !t.matches("[0-9a-f]+")) return null;
                groups.add(Integer.parseInt(t,16));
            }
        }
        return groups.stream().mapToInt(Integer::intValue).toArray();
    }

    private static boolean isLanIpv4Bytes(byte[] b) {
        int a=b[0]&0xff, c=b[1]&0xff;
        return a==10 || a==127 || (a==172 && c>=16 && c<=31) || (a==192 && c==168) || (a==169 && c==254);
    }

    private static boolean isLanIpv6Bytes(byte[] b) {
        boolean allZeroPrefix=true;
        for (int i=0;i<10;i++) if (b[i]!=0) { allZeroPrefix=false; break; }
        if (allZeroPrefix && b[10]==(byte)0xff && b[11]==(byte)0xff) {
            return isLanIpv4Bytes(new byte[]{b[12],b[13],b[14],b[15]});
        }
        boolean loopback=true;
        for (int i=0;i<15;i++) if (b[i]!=0) { loopback=false; break; }
        if (loopback && b[15]==1) return true;
        int b0=b[0]&0xff, b1=b[1]&0xff;
        if (b0==0xfe && (b1&0xc0)==0x80) return true;
        return (b0&0xfe)==0xfc;
    }
    private String qr(String payload) {
        try {
            var bits=new QRCodeWriter().encode(payload,BarcodeFormat.QR_CODE,420,420,Map.of(EncodeHintType.CHARACTER_SET,"UTF-8"));
            var image=new BufferedImage(bits.getWidth(),bits.getHeight(),BufferedImage.TYPE_INT_RGB);
            for(int y=0;y<bits.getHeight();y++) for(int x=0;x<bits.getWidth();x++) image.setRGB(x,y,bits.get(x,y)?0x000000:0xffffff);
            var bytes=new ByteArrayOutputStream(); ImageIO.write(image,"PNG",bytes);
            return "data:image/png;base64,"+Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (Exception ignored) { throw failure(HttpStatus.INTERNAL_SERVER_ERROR,"连接二维码生成失败，请重试"); }
    }
    private static ResponseStatusException failure(HttpStatus status,String message) { return new ResponseStatusException(status,message); }
}
