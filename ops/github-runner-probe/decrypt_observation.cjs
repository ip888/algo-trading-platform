const fs = require('node:fs');
const crypto = require('node:crypto');

function decrypt(envelope, privateKey) {
  if (envelope.version !== 1 || !['key', 'nonce', 'tag', 'ciphertext'].every(
    field => typeof envelope[field] === 'string')) {
    throw new Error('Unsupported observation envelope');
  }
  const nonce = Buffer.from(envelope.nonce, 'base64');
  const tag = Buffer.from(envelope.tag, 'base64');
  if (nonce.length !== 12 || tag.length !== 16) throw new Error('Invalid envelope');
  const key = crypto.privateDecrypt({
    key: privateKey, oaepHash: 'sha256', padding: crypto.constants.RSA_PKCS1_OAEP_PADDING,
  }, Buffer.from(envelope.key, 'base64'));
  const decipher = crypto.createDecipheriv('aes-256-gcm', key, nonce);
  decipher.setAuthTag(tag);
  const plaintext = Buffer.concat([
    decipher.update(Buffer.from(envelope.ciphertext, 'base64')), decipher.final(),
  ]);
  JSON.parse(plaintext.toString('utf8'));
  return plaintext;
}

function main() {
  const [inputPath, outputPath, extra] = process.argv.slice(2);
  const keyPath = process.env.BOT_OBSERVATION_KEY_FILE;
  if (!inputPath || !outputPath || extra || !keyPath) {
    console.error('Usage: set BOT_OBSERVATION_KEY_FILE and pass ENVELOPE_PATH OUTPUT_PATH');
    return 2;
  }
  try {
    const keyFd = fs.openSync(keyPath, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
    let privateKey;
    try {
      const stat = fs.fstatSync(keyFd);
      if (!stat.isFile() || (stat.mode & 0o077) !== 0 || stat.uid !== process.getuid()) {
        throw new Error('Expected an owner-only private key');
      }
      privateKey = fs.readFileSync(keyFd);
    } finally {
      fs.closeSync(keyFd);
    }
    const input = fs.readFileSync(inputPath, 'utf8').trim();
    const plaintext = decrypt(JSON.parse(input.replace(/^(?:\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z )?ENCRYPTED_INVENTORY=/, '')), privateKey);
    fs.writeFileSync(outputPath, plaintext, { flag: 'wx', mode: 0o600 });
    return 0;
  } catch {
    console.error('Observation could not be decrypted and saved. Check the envelope, private key and output path.');
    return 1;
  }
}
process.exitCode = main();
