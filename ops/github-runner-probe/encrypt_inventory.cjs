const fs = require('node:fs');
const crypto = require('node:crypto');
const plaintext = fs.readFileSync(0);
const publicKey = fs.readFileSync(__dirname + '/production-inventory.pub');
const key = crypto.randomBytes(32), nonce = crypto.randomBytes(12);
const cipher = crypto.createCipheriv('aes-256-gcm', key, nonce);
const ciphertext = Buffer.concat([cipher.update(plaintext), cipher.final()]);
const wrapped = crypto.publicEncrypt({key: publicKey, oaepHash:'sha256',
  padding:crypto.constants.RSA_PKCS1_OAEP_PADDING}, key);
console.log('ENCRYPTED_INVENTORY=' + JSON.stringify({version:1,
  key:wrapped.toString('base64'), nonce:nonce.toString('base64'),
  tag:cipher.getAuthTag().toString('base64'), ciphertext:ciphertext.toString('base64')}));
