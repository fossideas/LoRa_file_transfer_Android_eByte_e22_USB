# LoRa File Transfer (module `loraTransfer`) for Android and eByte E22 USB modules

Android app built on top of usb-serial-for-android https://github.com/mik3y/usb-serial-for-android  
Sends / receives files through a USB LoRa module
(CH340/CH341 on USB OTG). Same app on both devices: pick **Send** on one, **Receive** on the other.

* Serial port: 9600 baud, 8N1 (`Protocol.BAUD_RATE`)
* Throughput cap: 4000 bit/s (`Protocol.MAX_BPS`), enforced for every outgoing frame in `LoraLink`.
  Pacing counts 10 line bits per byte (start+stop included). Set `Protocol.BITS_PER_BYTE = 8` if the cap is for data bits only.
* Frames: max 240 bytes (7 header + up to 231 payload + 2 CRC16), see `Protocol.java`
* minSdk 29, targetSdk/compileSdk 35, Java

## Where to get modules

eByte LoRa USB Module price is around $10 in several online shopping platforms. You also will need a USB-OTG adaptor to connnect to Android smartphones and tablets. 

https://s.click.aliexpress.com/e/_c3TWWnE5  
https://link.amazon/B0c1O40l5  
https://amzn.to/4lfsfea  

## Configuration of the modules

Check out this project https://github.com/fossideas/E22-900T22U

## Protocol (half-duplex friendly selective repeat)
1. `START` (name, size, CRC32) -> `START_ACK`
2. sender transmits up to 16 packets (`WINDOW`) then a `POLL`
3. receiver answers `ACK(base, bitmap)`: first missing packet + 32-bit map of what it already has.
   Anything damaged (CRC16 error) or lost is simply "missing", and only those packets are re-sent in the next round.
4. lost POLL/ACK -> POLL is repeated after 6 s (up to 10 times)
5. when all packets are present the receiver verifies the whole-file CRC32 and sends `DONE`

Max file size: 65535 packets x 231 bytes ~= 15 MB. Received files go to
`Android/data/com.example.loratransfer/files/Download/`.

Expected speed: 231/240 x 400 B/s ~= 385 B/s at best (about 23 KB/min), a bit less with re-sends and ACK waits.

## Tests
`./gradlew :loraTransfer:testDebugUnitTest` runs sender and receiver against each other over a simulated link with
15-30 % frame loss, bit corruption, line noise and fragmented reads, and checks the rate limiter.

## Notes
* The module must be in transparent (pass-through) UART mode. If your module needs AT configuration
  (air data rate, packet size, channel), do it before; both modules need the same settings and 240-byte packets.
* Screen is kept on during transfers; a foreground service would be the next step for background transfers.

## Contact

Send suggestions and feedback to fossideasdev@gmail.com