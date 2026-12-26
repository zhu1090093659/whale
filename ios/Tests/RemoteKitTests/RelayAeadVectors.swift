// Embedded golden vectors from dsh-remote-bridge crypto.ts and AeadSession cross-check.
enum AeadGoldenVectors {
  static let json = #"""
{
  "protocolLabel": "dsh-remote-bridge/aead/v1",
  "version": 1,
  "scenarios": [
    {
      "name": "bootstrap-token-handshake",
      "secret": "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc",
      "rid": "6u_2814SZXPO1F61ja_Cdg",
      "initiatorPrivateKeyHex": "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff",
      "responderPrivateKeyHex": "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100",
      "initiatorPublicKeyB64": "BHmJU-foE0_fPBOfY9P7zMJSootspQWeYYN0qBIxJA8_yDJnrscl4YtmF2w2hdElcgGmcDOBlYWiKiljUBWa5ws",
      "responderPublicKeyB64": "BC9j-YwLFMYcUBpMRMwyAIa2JVZqGEDRD5GfzIOspXG9ubZ1FQ47bH_2MN-6aZniuwV69xedFHNsiD5M-vQST8M",
      "initiatorNonceHex": "000102030405060708090a0b0c0d0e0f",
      "responderNonceHex": "101112131415161718191a1b1c1d1e1f",
      "sharedSecretHex": "e81b44964e98dad2482b8c9d3fc760e20ae73e4982d8cc7c7362b8c845e2d3ef",
      "transcriptHex": "4e2a569cb697d13c266ffdddf3dc9d2f0ad743cd10cdcf0ad5fd00f7e9ea4b4d",
      "saltHex": "5a800e9eed166b0365f803ab9d89bb4fbf2a9af5580425bc7e200a0489085583",
      "c2sKeyHex": "058ef6ecb101c0d87ea45dd03ac8853460c61b058415eccc4fc688c206059a4a",
      "s2cKeyHex": "cdfb964eecaa51df1471237551dc91454885d0cf5bdd80859ab49d6c4b589e94",
      "confirmInitiatorB64": "0lKD6eqrcY_EQqFGejIJWrMNXkV3kJtAUxASvMcp_qI",
      "confirmResponderB64": "VmYjyedxI5FzSBqiibJc8aUVUphU6ok4MaOmcUHTiFw",
      "frames": {
        "hi": "{\"t\":\"aead.hi\",\"v\":1,\"rid\":\"6u_2814SZXPO1F61ja_Cdg\",\"epk\":\"BHmJU-foE0_fPBOfY9P7zMJSootspQWeYYN0qBIxJA8_yDJnrscl4YtmF2w2hdElcgGmcDOBlYWiKiljUBWa5ws\",\"n\":\"AAECAwQFBgcICQoLDA0ODw\"}",
        "accept": "{\"t\":\"aead.accept\",\"v\":1,\"epk\":\"BC9j-YwLFMYcUBpMRMwyAIa2JVZqGEDRD5GfzIOspXG9ubZ1FQ47bH_2MN-6aZniuwV69xedFHNsiD5M-vQST8M\",\"n\":\"EBESExQVFhcYGRobHB0eHw\",\"cr\":\"VmYjyedxI5FzSBqiibJc8aUVUphU6ok4MaOmcUHTiFw\"}",
        "confirm": "{\"t\":\"aead.confirm\",\"ci\":\"0lKD6eqrcY_EQqFGejIJWrMNXkV3kJtAUxASvMcp_qI\"}"
      },
      "c2sSealed": [
        {
          "plaintext": "{\"t\":\"req\",\"id\":1,\"m\":\"hello\",\"p\":{\"proto\":1,\"minor\":1,\"client\":\"vector-test\",\"cap\":[]}}",
          "d": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
          "hex": "010000000000000000936bd780088637ceba804090c7341d925050e59c20839ea7fd39470e684f815c663e1880293c919d08112e2125cb3095f2a969067cd6c0d886ea094a3cfd9dfff306f4f6ca907f05760f4c113f0d04ef13480feb7b089c64a46c5ae8730e5e59405a8e529518b257"
        },
        {
          "plaintext": "{\"t\":\"req\",\"id\":2,\"m\":\"pair.begin\",\"p\":{\"token\":\"placeholder\"}}",
          "d": "AQAAAAAAAAABan0HLWIc5polUWZg4bDlz8PmlPAJTT2x76Ss16jiCy6OmzdWZDkEswZb9uesMzJ-cuXX9oToliir1wDASuXpJrrdCSlqXMdt2a5M0-_5Iw",
          "hex": "0100000000000000016a7d072d621ce69a25516660e1b0e5cfc3e694f0094d3db1efa4acd7a8e20b2e8e9b3756643904b3065bf6e7ac33327e72e5d7f684e89628abd700c04ae5e926badd09296a5cc76dd9ae4cd3eff923"
        }
      ],
      "s2cSealed": [
        {
          "plaintext": "{\"t\":\"res\",\"id\":1,\"ok\":true,\"r\":{\"proto\":1,\"minor\":22,\"server\":\"dsh-remote-bridge\",\"auth\":\"unpaired\"}}",
          "d": "AQAAAAAAAAAAELhyuvFo6KS00EFLOT4_bcIWjGKCVMhu-bCC4bUQ25xHtkiSiF6tCap_ZRezFMWS9cVA5Y0whzjqCl-BGwbiSMR_dBQ0RrhTs9knN3vc0c9U9qS0OYau38UlpFTsSq1FnsgvJTkuw0pKoeVlI5KRXWV1cNrVJw",
          "hex": "01000000000000000010b872baf168e8a4b4d0414b393e3f6dc2168c628254c86ef9b082e1b510db9c47b64892885ead09aa7f6517b314c592f5c540e58d308738ea0a5f811b06e248c47f74143446b853b3d927377bdcd1cf54f6a4b43986aedfc525a454ec4aad459ec82f25392ec34a4aa1e5652392915d657570dad527"
        },
        {
          "plaintext": "{\"t\":\"res\",\"id\":2,\"ok\":true,\"r\":{\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}}",
          "d": "AQAAAAAAAAABp9eMylBK1jopz3zl90mOv-nW5Ye3fkLAZfIQNZgVixW_u5gXqicRTmflPc44roDiU56Ljm715aBfeSKX5HvWcuwCQopTbbS-bGFf6H5Htn3BfPE",
          "hex": "010000000000000001a7d78cca504ad63a29cf7ce5f7498ebfe9d6e587b77e42c065f2103598158b15bfbb9817aa27114e67e53dce38ae80e2539e8b8e6ef5e5a05f792297e47bd672ec02428a536db4be6c615fe87e47b67dc17cf1"
        }
      ],
      "negative": {
        "firstD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "replayD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "tamperedD": "AQAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslY",
        "wrongKeyD": "AQAAAAAAAAAAGvrQkMGweY2QJaNGrR9plIzDi5RR5okzc3nsp23FOBbP8zJ284AEiquYwk60hSXDKO_abbPNGMqqQu55aF_bQPH4VQHZWtpEPpmG_cGQzHYZKKyCeKbw8QZDxzsvxOD4PCXvRyjNvxA",
        "badVersionD": "AgAAAAAAAAAAk2vXgAiGN866gECQxzQdklBQ5Zwgg56n_TlHDmhPgVxmPhiAKTyRnQgRLiElyzCV8qlpBnzWwNiG6glKPP2d__MG9PbKkH8Fdg9MET8NBO8TSA_rewicZKRsWuhzDl5ZQFqOUpUYslc",
        "note": "replayD: feed after firstD on same receiver -> ignore (replay), keep socket alive and continue accepting next counter. tamperedD/wrongKeyD/badVersionD: feed to a fresh receiver -> unrecoverable integrity/version failure, close/throw."
      },
      "sanity": {
        "firstAccepted": true,
        "replayIgnored": true,
        "tamperRejected": true
      }
    },
    {
      "name": "device-token-hash-reconnect",
      "secret": "82a839a3520223db5e7052a2f781aa17d711ae6db8a0d820ad0705a7b1a1c660",
      "rid": "KOXNsPkmPj1Qw40Bj0aORw",
      "initiatorPrivateKeyHex": "11223344556677889900aabbccddeeff11223344556677889900aabbccddee",
      "responderPrivateKeyHex": "3344556677889900aabbccddeeff0011223344556677889900aabbccddeeff",
      "initiatorPublicKeyB64": "BCMDVm-4aLDh5aes5KmEQlpy-LkwCOyj36AzcxD0trLVOuCsj6d4pW7l71KU7UQ1LTWCn1k8-fzG8V6oqLyBdDI",
      "responderPublicKeyB64": "BMlgPlA3alIi5spNGAejRUQuPRokBz9dB6DdqAyAA5EkHxAZ-oK7DfQRA5UEFVrOpbk-5Zkrei0RBU067TvVurs",
      "initiatorNonceHex": "f0e0d0c0b0a090807060504030201000",
      "responderNonceHex": "ffeeddccbbaa99887766554433221100",
      "sharedSecretHex": "928d18305ba8a2834084d3709764d77af23f2e539be611056321cf71ac9646e6",
      "transcriptHex": "e61f730bd520a46125f62f319593fd7ff43a7745d4cf128dcac64e0822c7fe49",
      "saltHex": "eb932d7e6a40d2a46d29ce930e553e3065368f43e7e57ba75fe536cf2d2c3e70",
      "c2sKeyHex": "ede466f6acc7da20d2ccf4774c6424b57b8c1532d2b71678289f38ede2a89225",
      "s2cKeyHex": "5e8d6f6636629a3421baef1685a68f0aef56a72e0e778c64180077edc8da0698",
      "confirmInitiatorB64": "cKIF0iUjGayEKOgjjMQ7a9hmhxwxibZKBKXG_twstlk",
      "confirmResponderB64": "5-Q9Jj208ndRm0VmaihMX5C_w2h8xevxCeXC48L2y6s",
      "frames": {
        "hi": "{\"t\":\"aead.hi\",\"v\":1,\"rid\":\"KOXNsPkmPj1Qw40Bj0aORw\",\"epk\":\"BCMDVm-4aLDh5aes5KmEQlpy-LkwCOyj36AzcxD0trLVOuCsj6d4pW7l71KU7UQ1LTWCn1k8-fzG8V6oqLyBdDI\",\"n\":\"8ODQwLCgkIBwYFBAMCAQAA\"}",
        "accept": "{\"t\":\"aead.accept\",\"v\":1,\"epk\":\"BMlgPlA3alIi5spNGAejRUQuPRokBz9dB6DdqAyAA5EkHxAZ-oK7DfQRA5UEFVrOpbk-5Zkrei0RBU067TvVurs\",\"n\":\"_-7dzLuqmYh3ZlVEMyIRAA\",\"cr\":\"5-Q9Jj208ndRm0VmaihMX5C_w2h8xevxCeXC48L2y6s\"}",
        "confirm": "{\"t\":\"aead.confirm\",\"ci\":\"cKIF0iUjGayEKOgjjMQ7a9hmhxwxibZKBKXG_twstlk\"}"
      },
      "c2sSealed": [
        {
          "plaintext": "{\"t\":\"req\",\"id\":1,\"m\":\"hello\",\"p\":{\"proto\":1,\"minor\":1,\"client\":\"android/0.1\",\"cap\":[]}}",
          "d": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
          "hex": "010000000000000000dea81c2e0691c54227d6d74965c6b070f69d37aea03f0bddd8fd1733df1aba6ed4594b11355787677fb8c823fc2a3417f4d2c94818628bd02391f25ec2d12a5ade5d3408ba9b3066be43b2740fa9b888f3c7d4a3381989fbdfad1704634d080925be3dc8a6e0b68c"
        }
      ],
      "s2cSealed": [
        {
          "plaintext": "{\"t\":\"res\",\"id\":1,\"ok\":true,\"r\":{\"proto\":1,\"minor\":22,\"auth\":\"paired\"}}",
          "d": "AQAAAAAAAAAAl0AGqME6wLJW3QwC2YDhUpzUrRdzSsus6oIP8FkrBdWnjZReshwq2Cw3-5u8yf1i6N6K5SrrmMydNT1_PY7zvbXlFsAAIap9aGMU_xLqtt1uoni8Gm3S",
          "hex": "010000000000000000974006a8c13ac0b256dd0c02d980e1529cd4ad17734acbacea820ff0592b05d5a78d945eb21c2ad82c37fb9bbcc9fd62e8de8ae52aeb98cc9d353d7f3d8ef3bdb5e516c00021aa7d686314ff12eab6dd6ea278bc1a6dd2"
        }
      ],
      "negative": {
        "firstD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "replayD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "tamperedD": "AQAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgto0",
        "wrongKeyD": "AQAAAAAAAAAAGvrQkMGweY2QJaNGrR9plIzDi5RR5okzc3nsp23FOBbP8zJ284AEiquYwk60hSXDKO_abbPNGMqqQu55aF_bQPHvXgbfWsENZczbuMGQzHYZKKyCeKbw8QAt--WgdrYg6NFOgNiQYJo",
        "badVersionD": "AgAAAAAAAAAA3qgcLgaRxUIn1tdJZcawcPadN66gPwvd2P0XM98aum7UWUsRNVeHZ3-4yCP8KjQX9NLJSBhii9AjkfJewtEqWt5dNAi6mzBmvkOydA-puIjzx9SjOBmJ-9-tFwRjTQgJJb49yKbgtow",
        "note": "replayD: feed after firstD on same receiver -> ignore (replay), keep socket alive and continue accepting next counter. tamperedD/wrongKeyD/badVersionD: feed to a fresh receiver -> unrecoverable integrity/version failure, close/throw."
      },
      "sanity": {
        "firstAccepted": true,
        "replayIgnored": true,
        "tamperRejected": true
      }
    }
  ]
}
"""#
}
