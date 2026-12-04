package com.example.huaweistickvpn.ppp

object PppConstants {
    const val HDLC_FLAG = 0x7E
    const val HDLC_ESCAPE = 0x7D
    const val HDLC_ESCAPE_XOR = 0x20
    const val HDLC_ADDRESS = 0xFF
    const val HDLC_CONTROL = 0x03

    // PPP Protocols
    const val PROTO_IPV4 = 0x0021
    const val PROTO_IPV6 = 0x0057
    const val PROTO_IPCP = 0x8021
    const val PROTO_IPV6CP = 0x8057
    const val PROTO_CCP = 0x80FD
    const val PROTO_LCP = 0xC021
    const val PROTO_PAP = 0xC023
    const val PROTO_CHAP = 0xC223

    // LCP / IPCP Packet Codes
    const val CODE_CONFIGURE_REQUEST = 1
    const val CODE_CONFIGURE_ACK = 2
    const val CODE_CONFIGURE_NAK = 3
    const val CODE_CONFIGURE_REJECT = 4
    const val CODE_TERMINATE_REQUEST = 5
    const val CODE_TERMINATE_ACK = 6
    const val CODE_CODE_REJECT = 7
    const val CODE_PROTOCOL_REJECT = 8
    const val CODE_ECHO_REQUEST = 9
    const val CODE_ECHO_REPLY = 10
    const val CODE_DISCARD_REQUEST = 11

    // PAP Codes
    const val PAP_AUTH_REQUEST = 1
    const val PAP_AUTH_ACK = 2
    const val PAP_AUTH_NAK = 3

    // CHAP Codes
    const val CHAP_CHALLENGE = 1
    const val CHAP_RESPONSE = 2
    const val CHAP_SUCCESS = 3
    const val CHAP_FAILURE = 4

    const val CHAP_ALG_MD5 = 0x05

    // LCP Options
    const val LCP_OPT_MRU = 1
    const val LCP_OPT_ACCM = 2
    const val LCP_OPT_AUTH_PROTO = 3
    const val LCP_OPT_MAGIC_NUMBER = 5
    const val LCP_OPT_PFC = 7
    const val LCP_OPT_ACFC = 8

    // IPCP Options
    const val IPCP_OPT_IP_COMPRESSION = 2
    const val IPCP_OPT_IP_ADDRESS = 3
    const val IPCP_OPT_PRIMARY_DNS = 129
    const val IPCP_OPT_SECONDARY_DNS = 131
}
