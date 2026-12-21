**LoginPhaseProxy** is a somewhat "*simple*" Velocity Plugin that allows you to proxy the LoginPluginMessagePacket from backend server to the player and LoginPluginResponsePacket from the player to the backend server. This is useful for modded backend servers that rely on Login Plugin Message communication to work, such as [AutoModpack](https://github.com/Skidamek/AutoModpack).

<p align="center">
    <a href="https://github.com/caiostoduto/LoginPhaseProxy/releases"><img src="https://img.shields.io/github/downloads/caiostoduto/LoginPhaseProxy/total?logo=github&label=Downloads&style=flat&labelColor=242629&color=242629" alt="GitHub Total Downloads"></a>
    <a href="https://modrinth.com/mod/loginphaseproxy"><img src="https://img.shields.io/modrinth/dt/7wsZKGbN?logo=modrinth&label=Downloads&style=flat&labelColor=242629&color=242629" alt="Modrinth Downloads"></a>
</p>

## 🔁 When to use

| Author(s)                               | Mod                                                                            |
|-----------------------------------------|--------------------------------------------------------------------------------|
| [Skidam](https://github.com/Skidamek)   | [AutoModpack](https://github.com/Skidamek/AutoModpack) (Fabric/Forge/Neoforge) |

> You're welcome to suggest new use cases via [Issue](https://github.com/caiostoduto/LoginPhaseProxy/issues/new/choose) or [Pull Request](https://github.com/caiostoduto/LoginPhaseProxy/pulls)!

## ❓ What does it solve (detailed)

![Sequence Diagram](/docs/sequence_diagram_original.png)
<p align="center">
  <sup>Normal Setup ⦁ Made in <a href="https://www.figma.com/">Figma</a></sup>
</p>

On a normal Velocity setup, when a player connects to the proxy, they go through the (P ↔ V) Login Phase, exchanging packets with the Velocity until the proxy sends a Server Login Success Packet, completing the (P ↔ V) Login Phase and triggering the backend connection process. The backend server then goes through its own (V ↔ B) Login Phase, where it may send Login Plugin Message Packets to the Velocity, and they can't be forwarded to the player, because the (P ↔ V) Login Phase is already complete, so Velocity reponds them with an empty data Login Plugin Response Packet, as it doesn't know how to handle them. This is a problem for modded backend servers that rely on Login Plugin Message communication to work, such as [AutoModpack](https://github.com/Skidamek/AutoModpack), as they won't be able to send the necessary data to the player during the Login Phase, and the player won't be able to join the backend server. This plugin tries to solve this issue by proxying the Login Plugin Message communication between the player and the backend server, allowing modded backend servers to work with Velocity without any issues.

## ✨ How it works (detailed)

~~Basically black magic 🪄🔮~~. It uses [Java Reflection](https://www.oracle.com/technical-resources/articles/java/javareflection.html) to access the internal Velocity classes [ProxyServer](https://github.com/PaperMC/Velocity/blob/ad8de4361c9d6e93b818d3381e85b14e0c90ad05/proxy/src/main/java/com/velocitypowered/proxy/VelocityServer.java) -> [ConnectionManager](https://github.com/PaperMC/Velocity/blob/dev/3.0.0/proxy/src/main/java/com/velocitypowered/proxy/network/ConnectionManager.java)<sup>[[1]](/src/main/java/com/caiostoduto/loginPhaseProxy/initializer/VelocityChannelInitializer.java)</sup> to override the serverChannelInitializer<sup>[[2]](/src/main/java/com/caiostoduto/loginPhaseProxy/initializer/FrontendChannelInitializer.java)</sup> and backendChannelInitializer<sup>[[3]](/src/main/java/com/caiostoduto/loginPhaseProxy/initializer/BackendChannelInitializer.java)</sup>, so it can intercept the Velocity communication with the player (P <-> V)<sup>[[4]](/src/main/java/com/caiostoduto/loginPhaseProxy/intercept/FrontendInterceptor.java)</sup> and backend server (V <-> S)<sup>[[5]](/src/main/java/com/caiostoduto/loginPhaseProxy/intercept/BackendInterceptor.java)</sup>, respectively.

![Sequence Diagram](/docs/sequence_diagram_plugin.png)
<p align="center">
  <sup>Plugin Implementation ⦁ Made in <a href="https://www.figma.com/">Figma</a></sup>
</p>

With that, our plugin watches the Login Phase player connection until it sees the ServerLoginSuccessPacket<sup>(6)</sup>, holding it back instead of sending it to the player (a SetCompressionPacket<sup>(5)</sup> goes to the player as usual), and synthetically sends a LoginAcknowledgedPacket<sup>(7)</sup> (clientProtocolVersion >= ProtocolVersion.MINECRAFT_1_20_2) to the Velocity pipeline, tricking it into thinking the Login Phase is complete and starting the backend connection process. Velocity keeps its own state meanwhile: a small decoder<sup>[[6]](/src/main/java/com/caiostoduto/loginPhaseProxy/intercept/ClientLoginDecoder.java)</sup> in front of Velocity's decoder reads the player's login packets, and our plugin encodes the login packets it sends to the player itself<sup>[[7]](/src/main/java/com/caiostoduto/loginPhaseProxy/intercept/FrontendLoginGate.java)</sup>.

If the backend server sends a LoginPluginMessagePacket<sup>(10)</sup> during its Login Phase, our plugin will intercept it and send it to the player<sup>(11)</sup>, and if the player sends a LoginPluginResponsePacket<sup>(12)</sup>, our plugin will intercept it and send it to the backend server<sup>(13)</sup>. This way, we can effectively proxy the LoginPluginMessagePacket and LoginPluginResponsePacket between the player and the backend server, allowing modded backend servers to work with Velocity without any issues. Then, when the backend server ends the Login Phase sending the ServerLoginSuccessPacket<sup>(15)</sup>, our plugin will send the held ServerLoginSuccessPacket to the player, completing the Login Phase and allowing the player to join the backend server as normal. When the player then sends its own LoginAcknowledgedPacket<sup>(16)</sup>, our plugin drops it, since Velocity already got the synthetic one.

So, yeah, *basically black magic* 🪄🔮. Yayyyy!

## 🙏 Acknowledgements

- [Skidam](https://github.com/Skidamek), who inspired me to create this plugin!
- [lucas-gcp](https://github.com/lucas-gcp), who supported me and helped with testing!
- **Suerion**, who helped with testing and provided valuable feedback!
- All contributors who contributed to this plugin, whether by reporting issues, suggesting features, or contributing code!