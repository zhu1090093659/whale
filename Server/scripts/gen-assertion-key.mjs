#!/usr/bin/env node
// 生成 ACCOUNT_ASSERTION_KEY_JWK 要的那把 P-256 私钥：单行 JSON 打到 stdout，不落盘、不写日志。
// 用法：node scripts/gen-assertion-key.mjs   （管道进 secret 存放处，别让输出进 shell history 或 issue）
// 形状与 internal/api/assertion.go 的 readPrivateJWK 逐字段对齐：kty/crv/x/y/d/kid，多一个字段都不带。
// kid 由公钥 x/y 派生（sha256 的前 16 个 base64url 字符），同一把钥匙导不出第二种 kid。
// 输出含私钥：README 的配置一节只把它写进进程环境，公钥由服务自己经 JWKS 端点公布。
import { createHash, generateKeyPairSync } from "node:crypto";

/** 曲线写死在服务侧（importKey 与 JWKS 都只认这条），生成端不提供第二个选择。 */
const CURVE = "P-256";

const { privateKey } = generateKeyPairSync("ec", { namedCurve: CURVE });
const jwk = privateKey.export({ format: "jwk" });
const kid = createHash("sha256").update(`${jwk.x}.${jwk.y}`).digest("base64url").slice(0, 16);

process.stdout.write(JSON.stringify({ kty: "EC", crv: CURVE, x: jwk.x, y: jwk.y, d: jwk.d, kid }) + "\n");
