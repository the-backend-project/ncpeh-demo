import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/// A client of the contact point as the contact point of another country would be, for trying the demo out and for
/// bin/check-compose.sh. Run with the libraries of the API, which have Nimbus JOSE + JWT:
///
///   java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java generate-key
///   java -cp 'modules/apps/ncpeh/api/target/lib/*' bin/NcpClient.java summary <issuer> <api> <client id> <private JWK> <identity number>
///
/// `generate-key` prints a new private EC key of P-256 as a JWK, and its public JWK set on the next line. `summary` gets
/// an access token with a client assertion signed by the key (`private_key_jwt`), bound by DPoP to a key of its own, and
/// asks the API for the Patient Summary of the identity number as a doctor of the client's country. It prints the status
/// and the body of the answer, and on standard error how long the token and the summary took, which
/// bin/measure-azure-cold-start.sh reads.
public class NcpClient {

  public static void main(String[] args) throws Exception {
    switch (args.length > 0 ? args[0] : "") {
      case "generate-key" -> {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID(UUID.randomUUID().toString()).generate();
        System.out.println(key.toJSONString());
        System.out.println(new JWKSet(key.toPublicJWK()).toString());
      }
      case "summary" -> summary(URI.create(args[1]), URI.create(args[2]), args[3], ECKey.parse(args[4]), args[5]);
      default -> {
        System.err.println("Usage: NcpClient generate-key | summary <issuer> <api> <client id> <private JWK> <identity number>");
        System.exit(2);
      }
    }
  }

  private static void summary(URI issuer, URI api, String clientId, ECKey clientKey, String identityNumber) throws Exception {
    ECKey proofKey = new ECKeyGenerator(Curve.P_256).generate();
    HttpClient http = HttpClient.newHttpClient();
    String tokenUrl = issuer.toString().replaceAll("/$", "") + "/token";
    var assertion = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType("client-authentication+jwt")).keyID(clientKey.getKeyID()).build(),
        new JWTClaimsSet.Builder()
            .issuer(clientId)
            .subject(clientId)
            .audience(issuer.toString())
            .jwtID(UUID.randomUUID().toString())
            .issueTime(new Date())
            .expirationTime(Date.from(Instant.now().plusSeconds(60)))
            .build());
    assertion.sign(new ECDSASigner(clientKey));
    long t0 = System.nanoTime();
    String form = "grant_type=client_credentials&scope=patient-summary"
        + "&client_assertion_type=" + encode("urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
        + "&client_assertion=" + assertion.serialize();
    HttpResponse<String> token = http.send(
        HttpRequest.newBuilder(URI.create(tokenUrl))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("DPoP", proof(proofKey, "POST", tokenUrl, null))
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build(),
        HttpResponse.BodyHandlers.ofString());
    long t1 = System.nanoTime();
    System.err.printf("Token: %d in %d ms%n", token.statusCode(), (t1 - t0) / 1_000_000);
    if (token.statusCode() != 200) {
      System.out.println(token.statusCode());
      System.out.println(token.body());
      System.exit(1);
    }
    String accessToken = (String) JSONObjectUtils.parse(token.body()).get("access_token");
    String url = api.toString().replaceAll("/$", "") + "/Patient/$summary";
    String identifier = "urn:oid:2.16.578.1.12.4.1.4.1|" + identityNumber;
    HttpResponse<String> summary = http.send(
        HttpRequest.newBuilder(URI.create(url + "?identifier=" + encode(identifier)))
            .header("Authorization", "DPoP " + accessToken)
            .header("DPoP", proof(proofKey, "GET", url, accessToken))
            .header("Accept", "application/fhir+json")
            .header("X-Request-Id", UUID.randomUUID().toString())
            .header("X-Professional-Id", "se-hcp-1001")
            .header("X-Professional-Name", "Astrid Lindqvist")
            .header("X-Professional-Role", "Physician")
            .header("X-Purpose-Of-Use", "TREAT")
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
    System.err.printf("Summary: %d in %d ms%n", summary.statusCode(), (System.nanoTime() - t1) / 1_000_000);
    System.out.println(summary.statusCode());
    System.out.println(summary.body());
  }

  /// A DPoP proof of the request, with the hash of the access token if there is one
  private static String proof(ECKey key, String method, String url, String accessToken) throws Exception {
    var claims = new JWTClaimsSet.Builder()
        .jwtID(UUID.randomUUID().toString())
        .claim("htm", method)
        .claim("htu", url)
        .issueTime(new Date());
    if (accessToken != null)
      claims.claim("ath", Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.US_ASCII))).toString());
    var proof = new SignedJWT(
        new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType("dpop+jwt")).jwk(key.toPublicJWK()).build(),
        claims.build());
    proof.sign(new ECDSASigner(key));
    return proof.serialize();
  }

  private static String encode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }
}
