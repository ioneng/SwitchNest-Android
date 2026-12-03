# Experimental GitHub HTTPS proxy

**Test with a laptop only; do not connect a Switch 2 yet.** This is not a
certified Nintendo-blocking firewall and does not establish hotspot isolation.
It does not change DNS, turn on tethering, intercept TLS or route arbitrary
client traffic. Existing offline mode and local responder on port 8080 remain
unchanged. Debug builds have a separate application ID and label.

1. Keep the console disconnected. Choose AndroidShare (local-only hotspot),
   save settings and start the hotspot with the phone online. Do not enable
   normal Android internet tethering. Connect a laptop with other network
   interfaces/VPN/proxies disabled.
2. First test direct IPv4 and IPv6 internet access with the proxy disabled.
   Any successful external connection means the setup is not isolated; stop.
   Example: `curl --noproxy '*' -4 --connect-timeout 5 https://1.1.1.1/`;
   repeat with IPv6 `https://[2606:4700:4700::1111]/`. Also verify routes and
   DNS independently. DNS failure alone is not evidence of isolation.
3. In Settings > Advanced diagnostics, start the GitHub test proxy. The app
   shows its hotspot address and port 8081. Use the explicit proxy only:
   `curl -v --proxy http://GATEWAY:8081 https://api.github.com/`.
   Expect a CONNECT 200 and a valid TLS connection.
4. Check the negative control: `curl -v --proxy http://GATEWAY:8081 https://example.com/`.
   Expect CONNECT 403. Do not test with real Nintendo services.
5. Stop the proxy, retry GitHub through it, and confirm the listener is closed.
   Repeat isolation tests with the proxy on and after hotspot recovery.

The exact host allowlist is in GithubProxyPolicy.kt. This prototype allows
only CONNECT to port 443 and public IPv4 destinations resolved by the selected
validated Android network. It has no TLS interception and cannot enforce
the encrypted request contents or prevent every possible service reachable
through a shared allowed host. It has no authentication beyond restricting
peers to the hotspot subnet, so use a trusted password and client only.
It intentionally does not support SOCKS, arbitrary HTTP, IPv6 upstream,
Wi-Fi Direct, automatic re-enabling or app-specific routing. It cannot
protect against Android/OEM forwarding bugs or another network route.
Whether Horizon and each homebrew app respect an explicit HTTP proxy remains
untested. Do not interpret successful laptop testing as a no-ban guarantee.
