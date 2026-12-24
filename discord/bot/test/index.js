// 兼容入口：Node 25/26 会把目录参数落到 index.js，由它统一加载本目录下的所有测试文件。
// 用 glob（`node --test 'discord/bot/test/*.test.mjs'`）时这个文件不会被选中。
require('./bot.test.mjs');
require('./properties.test.mjs');
