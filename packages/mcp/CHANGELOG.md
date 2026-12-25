# Changelog

## [0.5.0](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.4.3...dockside-mcp%400.5.0) (2026-12-25)

### Features

* connect Cursor, Codex and GitHub Copilot to Dockside ([f26c314](https://github.com/sbaiahmed1/dockside/commit/f26c3145a33cf187106c00ddc7b0d5f89b4e5329))
* **core:** add dropped files to the device ([26ff1ef](https://github.com/sbaiahmed1/dockside/commit/26ff1ef37f8ffd2f57a0a6f4d60d8cb3337162be))
* **core:** answer an alert by its button with rn_alert ([a0e8725](https://github.com/sbaiahmed1/dockside/commit/a0e8725195966c5491bb7c96dbccee79babc01c7))
* **core:** browse the app's files in the Storage tab ([16f4cf6](https://github.com/sbaiahmed1/dockside/commit/16f4cf69cd1deda6f8be4f3ea2870578736fe1b0))
* **core:** check in a flow what the app sent ([f58fce9](https://github.com/sbaiahmed1/dockside/commit/f58fce9420e858bfb2c3f81118761ae0748c8dc5))
* **core:** clear what the app stored with rn_clear_app_data ([0b9d82f](https://github.com/sbaiahmed1/dockside/commit/0b9d82f7ec21994db1c3ecc57cdc6afc5279224c))
* **core:** copy the device's clipboard to the Mac ([dd48aff](https://github.com/sbaiahmed1/dockside/commit/dd48aff6a55960e04299af414d86fde2b6be8874))
* **core:** empty a field before typing, and press a key several times ([910301a](https://github.com/sbaiahmed1/dockside/commit/910301af65ddc2b13130bb7e75db792330d91739))
* **core:** hold a tap, and take a picture while it is pressed ([3dc738f](https://github.com/sbaiahmed1/dockside/commit/3dc738ff5294619e63daa6ac8349fe29db57bbda))
* **core:** name a flow's steps by what only one element has, and warn when it checks nothing ([3e57271](https://github.com/sbaiahmed1/dockside/commit/3e5727194ebf2845bade7cfdd74a85c0da3dd92d))
* **core:** send the Android emulator calls and texts with rn_phone ([a114af5](https://github.com/sbaiahmed1/dockside/commit/a114af59aa4de3642cd471cdab2b03be2359f156))
* **core:** start the app with arguments, from rn_run_app and from a test's launchApp ([7ab1368](https://github.com/sbaiahmed1/dockside/commit/7ab1368e7a6b13b8038b5f8ddae57104b4147f75))
* fold and unfold the iPhone Duo, and show the screen that is lit ([d1965a0](https://github.com/sbaiahmed1/dockside/commit/d1965a0236a14f6c1e39bf63600510a93ab47f4f))
* **mcp:** answer with the screen after each action ([ffaf001](https://github.com/sbaiahmed1/dockside/commit/ffaf0012b77aeba3fe836f39c7af4460f6d47f34))
* **mcp:** compare a screen with a saved picture ([bc53e36](https://github.com/sbaiahmed1/dockside/commit/bc53e36100ec7b16e8388167f1a11071b6945790))
* **mcp:** give agents one short skill along with the tools ([7027c36](https://github.com/sbaiahmed1/dockside/commit/7027c36bae6c315293d71832b9d1e5635278b224))
* **mcp:** keep seldom used tools out of the agent's list, and run any tool from a script ([b337ac9](https://github.com/sbaiahmed1/dockside/commit/b337ac909e5b03266c4a7f065531b3dd43f6e7d5))
* **mcp:** let agents record and run Maestro flows ([e9f28d8](https://github.com/sbaiahmed1/dockside/commit/e9f28d80ed182631cf19e638dfdbfe352747d923))
* **mcp:** let one agent at a time drive a device ([6c0398e](https://github.com/sbaiahmed1/dockside/commit/6c0398e67eb700062c8630755eaa0d7effa7d286))
* **mcp:** name the texts that changed since a saved picture ([1e5bccb](https://github.com/sbaiahmed1/dockside/commit/1e5bccb32e506d30de4d7718f925a4345393bc61))
* **mcp:** refuse pixel positions, read native logs from a cursor, log tool calls ([68ff28a](https://github.com/sbaiahmed1/dockside/commit/68ff28a12633994956b6eff24eeda32396d3b84f))
* **mcp:** rotate the device from an agent with rn_rotate ([b10eada](https://github.com/sbaiahmed1/dockside/commit/b10eada86293419b2646a800bbcdfddb7b973c24))
* **mcp:** run several tools in one call with rn_sequence ([7056e25](https://github.com/sbaiahmed1/dockside/commit/7056e253fcf4691da853b56939aacfd3fa9781b0))
* **mcp:** tell agents what each tool may do and how to start ([cbd41a1](https://github.com/sbaiahmed1/dockside/commit/cbd41a1f431d8bdc466b00d45dfd3e39f90fe7fc))
* **mcp:** tell from dockside_status whether the device, the app and the build tools are ready ([9b75585](https://github.com/sbaiahmed1/dockside/commit/9b7558591718583dead4011c5ce91929a9a0cdf6))
* **mcp:** type secrets by name and hide them in what agents read ([e5ab1b2](https://github.com/sbaiahmed1/dockside/commit/e5ab1b25fb6de961583b94f613832be14a7729dd))
* **mcp:** wait for an element, a still screen or a request ([973f9bb](https://github.com/sbaiahmed1/dockside/commit/973f9bb84aa006d0e96fa8f96d8d4a05099fa9b6))
* **network:** name GraphQL requests by operation and flag their errors ([89fba47](https://github.com/sbaiahmed1/dockside/commit/89fba475fb6fa290bc78297f32f40043e27a9270))
* **network:** show the call stack that made each request ([ebf5760](https://github.com/sbaiahmed1/dockside/commit/ebf57603d3ae0ea38bb330af9bde209fec338ab7))
* show touches in recordings, and shorten the parts where nothing moves ([1d9aa9a](https://github.com/sbaiahmed1/dockside/commit/1d9aa9a4f49c119bd3d27efa83ff9b184c5ff77f))

### Bug Fixes

* **core:** count a flow's requests from its own steps, and read a body only once ([df535dc](https://github.com/sbaiahmed1/dockside/commit/df535dcf479dc30098df9b31d81ac304f787f57f))
* **core:** fail a flow's step that was not done, and lift the finger when it is stopped ([280423e](https://github.com/sbaiahmed1/dockside/commit/280423e3ed62fdcbef54d4b1a5fc71eeb4301497))
* **core:** keep each start's own arguments, and their secrets out of errors ([c48fa08](https://github.com/sbaiahmed1/dockside/commit/c48fa087210d69548a628ebd15da4dd138531680))
* **core:** know an alert by its exact shape, and count its disabled buttons ([ae44a53](https://github.com/sbaiahmed1/dockside/commit/ae44a5379b5b640909f012e7216f3858293826b0))
* **core:** press one finger at a time, and never save a half drawn frame ([fe07fc8](https://github.com/sbaiahmed1/dockside/commit/fe07fc81748c7be090c449eaa0333c5f176f9dc9))
* **core:** refuse a hold that is no whole number, and call 500 ms a long press ([85c91ff](https://github.com/sbaiahmed1/dockside/commit/85c91ff2f3c2bfd51a5091f1878aae94bae81a09))
* **core:** stop clearing when the app does not quit, and say what stays ([35793f6](https://github.com/sbaiahmed1/dockside/commit/35793f60f2a3b6f6aee13614d350b13b1a0c0457))
* **mcp:** give each phone and each name its own picture, and compare what fills the status bar's place ([b615ab8](https://github.com/sbaiahmed1/dockside/commit/b615ab897f00784d7a3d5027652e75388e54127a))
* **mcp:** give rn_rotate its tool hints ([7d4a59c](https://github.com/sbaiahmed1/dockside/commit/7d4a59caaeb1e0f811baca4ef8fd1e2947f55457))
* **mcp:** give rn_sequence the hints of its riskiest step ([66b7b58](https://github.com/sbaiahmed1/dockside/commit/66b7b58ada5c7f010caef35d4c62f385ca31adc4))
* **mcp:** hide secrets before texts are cut, and after they change ([ace191a](https://github.com/sbaiahmed1/dockside/commit/ace191a9d298200670a4dedb679eda19510dcec3))
* **mcp:** hide secrets in more encodings, and in the page's data only ([758ac9d](https://github.com/sbaiahmed1/dockside/commit/758ac9d18b02412fbe6ba3ba421fa12474ee8ba8))
* **mcp:** keep a screen's reads within their time, and mark what is covered ([1942118](https://github.com/sbaiahmed1/dockside/commit/1942118ba327c158ac2268eadb47fa354d07de3a))
* **mcp:** keep hidden values out of the call log, and log refused calls ([771f80b](https://github.com/sbaiahmed1/dockside/commit/771f80bdcd5fed255db82aa5036a94054ff217b8))
* **mcp:** keep what the user set for Dockside when it is added to an agent again ([e79b60b](https://github.com/sbaiahmed1/dockside/commit/e79b60b73921bc25a67ca11e056e4c04d000007b))
* **mcp:** let a sequence that only reads run while another agent has the device ([b5ac051](https://github.com/sbaiahmed1/dockside/commit/b5ac05186e9b916d866e315fc61ee6b22d42d477))
* **mcp:** mark rn_device_clipboard read-only ([37184ea](https://github.com/sbaiahmed1/dockside/commit/37184ea28fca9917db0eb72538e5533dac90cd56))
* **mcp:** recognise a native log cursor from before a restart ([03255cc](https://github.com/sbaiahmed1/dockside/commit/03255cc7f5340d77e87af92eb1101e4f0bb234a2))
* **mcp:** say in the status that Android devices need the emulator, and what to do without an app ([bf81cf1](https://github.com/sbaiahmed1/dockside/commit/bf81cf1a87db087e891de0a8ebfdb917394f0924))
* **mcp:** take the old and the new device in one step ([381c432](https://github.com/sbaiahmed1/dockside/commit/381c4328d27991723b1b23c82ad8d933a46f47c9))
* **mcp:** wait for what is really there ([95ba238](https://github.com/sbaiahmed1/dockside/commit/95ba238e31eca632f1437fb5f65ae88f893ff194))
* **network:** read call stack columns right and map each place once ([268d5b4](https://github.com/sbaiahmed1/dockside/commit/268d5b4def57fbd646d3e8e098d8f85b5984d4ca))
* **network:** tell GraphQL from a search, and keep names after eviction ([1f867f6](https://github.com/sbaiahmed1/dockside/commit/1f867f6690d0f51fe4b2796bd176f91fb4784d41))

## [0.4.3](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.4.2...dockside-mcp%400.4.3) (2026-12-17)

### Bug Fixes

* **core:** inspect native alerts, menus and chrome, and iOS sheets where iOS draws them ([ea9d8eb](https://github.com/sbaiahmed1/dockside/commit/ea9d8eb66409266507c9a2342bed77b412e4a228))

## [0.4.2](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.4.1...dockside-mcp%400.4.2) (2026-12-15)

## [0.4.1](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.4.0...dockside-mcp%400.4.1) (2026-12-14)

## [0.4.0](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.3.0...dockside-mcp%400.4.0) (2026-12-11)

### Features

* **core:** host the MCP endpoint and instance file in McpHost, with Claude Desktop paths for Windows and Linux ([d875ae4](https://github.com/sbaiahmed1/dockside/commit/d875ae4cba220f37085b94b4b85fd4bbba24f36d))

### Bug Fixes

* **mcp:** name VS Code in dockside-mcp messages when Dockside runs there ([c894f8e](https://github.com/sbaiahmed1/dockside/commit/c894f8e65feceaccc18ff1740f024ef9744347a1))

## [0.3.0](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.2.0...dockside-mcp%400.3.0) (2026-12-06)

### Features

* **mcp:** give agents the other tabs, the CPU profiler and the timeline ([bdb9d1d](https://github.com/sbaiahmed1/dockside/commit/bdb9d1dde635cc0f45c5f2f5d9f2ad804374c31f))
* **mcp:** resend requests and use the app's commands and panels ([e65c880](https://github.com/sbaiahmed1/dockside/commit/e65c8806826d467114a4fe821638f2b0801f4130))

## [0.2.0](https://github.com/sbaiahmed1/dockside/compare/dockside-mcp%400.1.0...dockside-mcp%400.2.0) (2026-12-03)

### Features

* **mcp:** add rn_inspect_mode to switch Inspect Element on the device panel ([60ded46](https://github.com/sbaiahmed1/dockside/commit/60ded4641138523a5269f765ab864eb4311a076c))

## 0.1.0 (2026-12-03)
