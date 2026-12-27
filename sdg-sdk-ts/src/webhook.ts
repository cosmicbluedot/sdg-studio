/**
 * Verifies an outbound SDG Studio webhook {@code X-SDG-Signature: sha256=<hex>} header
 * using Web Crypto HMAC-SHA256 and constant-time digest comparison (zero dependencies).
 */
export async function verifyWebhookSignature(
  signingSecret: string,
  timestampHeader: string,
  rawBody: string,
  signatureHeader: string
): Promise<boolean> {
  if (!signingSecret || !timestampHeader || !signatureHeader?.startsWith('sha256=')) {
    return false;
  }
  const providedHex = signatureHeader.slice('sha256='.length).trim().toLowerCase();
  if (providedHex.length !== 64 || !/^[0-9a-f]+$/.test(providedHex)) {
    return false;
  }
  const encoder = new TextEncoder();
  const key = await globalThis.crypto.subtle.importKey(
    'raw',
    encoder.encode(signingSecret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const sigBuf = await globalThis.crypto.subtle.sign(
    'HMAC',
    key,
    encoder.encode(`${timestampHeader}.${rawBody}`)
  );
  const expectedHex = Array.from(new Uint8Array(sigBuf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  let diff = 0;
  for (let i = 0; i < expectedHex.length; i++) {
    diff |= expectedHex.charCodeAt(i) ^ providedHex.charCodeAt(i);
  }
  return diff === 0;
}
