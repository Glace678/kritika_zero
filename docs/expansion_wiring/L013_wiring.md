# L013 Next-Day Routing Wiring Checklist

- `Phase9GameplayRouter.handle` / `Phase9WireEquipmentCollections.crest` (`0xB7E4 MakeCrestItem`) -> delegate to `org.jfzr.expansion.l013.L013CrestMakeHandler.handlePacket(ctx.database(), ctx.config().resourceRoot(), clientSession.characterId(), inputPacket)` and reply `0x2F0B`.
- Post-commit `0xB7E4` success (`status == 0`) -> push updated `character_inventory` slot packet (`60812 SetItem`) for consumed material slots and granted `CONSUME_TAB` crest slot so client can immediately invoke `0x5B01 UseCrestItem`.
