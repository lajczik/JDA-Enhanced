/*
 * Copyright 2015 Austin Keener, Michael Ritter, Florian Spieß, and the JDA contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.dv8tion.jda.internal.interactions.command;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.CommandInteractionPayload;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.entities.EntityBuilder;
import net.dv8tion.jda.internal.entities.MemberImpl;
import net.dv8tion.jda.internal.entities.UserImpl;
import net.dv8tion.jda.internal.interactions.InteractionImpl;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

public class CommandInteractionPayloadImpl extends InteractionImpl implements CommandInteractionPayload {
    private final long commandId;
    private final List<OptionMapping> options;
    private final Long2ObjectMap<Object> resolved;
    private final String name;
    private final boolean isGuildCommand;
    private final Command.Type commandType;
    private String subcommand;
    private String group;

    @SuppressWarnings("fallthrough")
    public CommandInteractionPayloadImpl(JDAImpl jda, DataObject data) {
        super(jda, data);
        DataObject commandData = data.getObject("data");
        this.commandId = commandData.getUnsignedLong("id");
        this.name = commandData.getString("name");
        this.commandType = Command.Type.fromId(commandData.getInt("type", 1));
        // guild_id is always either null or the owner guild
        // (same as interaction guild_id)
        this.isGuildCommand = !commandData.isNull("guild_id");

        DataArray options = commandData.isNull("options") ? null : commandData.getArray("options");
        DataObject resolveJson = commandData.isNull("resolved") ? null : commandData.getObject("resolved");

        if (options != null && options.length() == 1) {
            DataObject option = options.getObject(0);
            switch (OptionType.fromKey(option.getInt("type"))) {
                case SUB_COMMAND_GROUP:
                    group = option.getString("name");
                    options = option.getArray("options");
                    option = options.getObject(0);
                case SUB_COMMAND:
                    subcommand = option.getString("name");
                    options = option.isNull("options") ? null : option.getArray("options"); // Flatten options
                    break;
                default:
                    break;
            }
        }

        if (resolveJson == null) {
            this.resolved = Long2ObjectMaps.emptyMap();
        } else {
            this.resolved = new Long2ObjectOpenHashMap<>();
            parseResolved(jda, resolveJson);
        }
        if (options == null || options.isEmpty()) {
            this.options = List.of();
        } else {
            int count = options.length();
            List<OptionMapping> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(new OptionMapping(options.getObject(i), resolved, getJDA(), getGuild()));
            }
            this.options = List.copyOf(list);
        }
    }

    private void parseResolved(JDAImpl jda, DataObject resolveJson) {
        EntityBuilder entityBuilder = jda.getEntityBuilder();

        DataObject users = resolveJson.isNull("users") ? null : resolveJson.getObject("users");
        if (users != null) {
            for (String userId : users.keys()) {
                DataObject userJson = users.getObject(userId);
                UserImpl userArg = entityBuilder.createUser(userJson);
                resolved.put(userArg.getIdLong(), userArg);
            }
        }

        if (!resolveJson.isNull("attachments")) {
            DataObject attachments = resolveJson.getObject("attachments");
            for (String id : attachments.keys()) {
                DataObject json = attachments.getObject(id);
                Message.Attachment file = entityBuilder.createMessageAttachment(json);
                resolved.put(file.getIdLong(), file);
            }
        }

        if (this.guild != null) {
            if (!resolveJson.isNull("members") && users != null) {
                DataObject members = resolveJson.getObject("members");
                for (String memberId : members.keys()) {
                    DataObject memberJson = members.getObject(memberId);
                    memberJson.put("user", users.getObject(memberId)); // Add user json as well for parsing
                    Member optionMember = interactionEntityBuilder.createMember(guild, memberJson);
                    if (optionMember instanceof MemberImpl) {
                        entityBuilder.updateMemberCache((MemberImpl) optionMember);
                    }
                    resolved.put(optionMember.getIdLong(), optionMember); // This basically upgrades user to member
                }
            }
            if (!resolveJson.isNull("roles")) {
                DataObject roles = resolveJson.getObject("roles");
                boolean detached = guild.isDetached();
                for (String roleId : roles.keys()) {
                    Role role = detached
                            ? interactionEntityBuilder.createRole(guild, roles.getObject(roleId))
                            : guild.getRoleById(roleId);
                    if (role != null) {
                        resolved.put(role.getIdLong(), role);
                    }
                }
            }
            if (!resolveJson.isNull("channels")) {
                DataObject channels = resolveJson.getObject("channels");
                for (String id : channels.keys()) {
                    DataObject channelJson = channels.getObject(id);
                    ChannelType channelType = ChannelType.fromId(channelJson.getInt("type"));
                    ISnowflake channelObj = channelType.isThread()
                            ? interactionEntityBuilder.createThreadChannel(guild, channelJson)
                            : channelType.isGuild()
                                    ? interactionEntityBuilder.createGuildChannel(guild, channelJson)
                                    : null;
                    if (channelObj != null) {
                        resolved.put(channelObj.getIdLong(), channelObj);
                    }
                }
            }
        }
    }

    @Nullable
    @Override
    public MessageChannelUnion getChannel() {
        return (MessageChannelUnion) super.getChannel();
    }

    @Nonnull
    @Override
    public Command.Type getCommandType() {
        return commandType;
    }

    @Nonnull
    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getSubcommandName() {
        return subcommand;
    }

    @Override
    public String getSubcommandGroup() {
        return group;
    }

    @Override
    public long getCommandIdLong() {
        return commandId;
    }

    @Override
    public boolean isGuildCommand() {
        return isGuildCommand;
    }

    @Nonnull
    @Override
    public List<OptionMapping> getOptions() {
        return options;
    }
}
