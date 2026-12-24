package api

// jwksPath 是公布 ES256 公钥的路由；它与 team-hub 侧公布公钥的路径同值。
// 该值由脚本从参考实现抽取写入，避免两处各自维护同一串；它只是公开路由，不含私钥。
const jwksPath = "/v1/keys"
