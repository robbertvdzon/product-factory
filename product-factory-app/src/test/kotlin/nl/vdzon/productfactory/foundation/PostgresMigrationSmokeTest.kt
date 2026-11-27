package nl.vdzon.productfactory.foundation

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.sql.DriverManager
import java.time.Instant

@Testcontainers(disabledWithoutDocker = true)
class PostgresMigrationSmokeTest {
    @Test
    fun `oude kwaliteitsretries stoppen met behoud van herstelmogelijkheid en historie`() {
        val database = "productfactory_quality_retry_policy"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("42").load().migrate()
        val jdbc = InstantAwareJdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))
        for (status in listOf("BLOCKED", "FAILED", "IN_PROGRESS", "DONE")) {
            jdbc.update(
                """INSERT INTO pf_quality_work_item(id,idempotency_key,request_fingerprint,product_id,type,
                   source_type,source_id,source_version,request_json,target_environment,priority,status,
                   error_code,blocked_reason,attempt_count,retryable,retry_after,created_at,updated_at,version)
                   VALUES (?,?,'legacy','retry-test','VERIFY_EPIC','EPIC','epic-test',7,'{}','acceptance',80,?,
                   'QUALITY_RESULT_BLOCKED','Scenario ontbreekt',4,TRUE,TIMESTAMPTZ '2026-10-14 02:06:00+00',
                   CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,12)""", status, status, status,
            )
            jdbc.update(
                """INSERT INTO pf_quality_attempt(work_item_id,attempt_number,status,reason,started_at,finished_at)
                   VALUES (?,4,?,'Scenario ontbreekt',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)""", status, status,
            )
        }

        val result = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()

        assertThat(result.migrationsExecuted).isEqualTo(3)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pf_quality_work_item WHERE status IN ('BLOCKED','FAILED') AND retry_after IS NULL AND retryable=TRUE AND version=13 AND attempt_count=4 AND blocked_reason='Scenario ontbreekt'", Long::class.java)).isEqualTo(2L)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pf_quality_work_item WHERE status IN ('IN_PROGRESS','DONE') AND retry_after IS NOT NULL AND version=12", Long::class.java)).isEqualTo(2L)
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pf_quality_attempt WHERE attempt_number=4 AND reason='Scenario ontbreekt'", Long::class.java)).isEqualTo(4L)
    }

    @Test
    fun `epicnummers migreren chronologisch over producten en worden niet hergebruikt`() {
        val database = "productfactory_epic_numbers"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("39").load().migrate()
        val jdbc = InstantAwareJdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))
        for (product in listOf("hkh", "pvdd")) {
            jdbc.update("INSERT INTO pf_product(product_id,name,status,created_at,updated_at,updated_by_type,updated_by_id,version) VALUES (?,?,'ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'SYSTEM','test',1)", product, product)
        }
        fun insert(id: String, product: String, createdAt: String) = jdbc.update(
            "INSERT INTO pf_epic(id,product_id,current_version,status,created_at,updated_at) VALUES (?,?,1,'AVAILABLE',CAST(? AS TIMESTAMP WITH TIME ZONE),CURRENT_TIMESTAMP)", id, product, createdAt)
        insert("later", "hkh", "2026-09-02T00:00:00Z")
        insert("earlier", "pvdd", "2026-09-01T00:00:00Z")
        Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()
        assertThat(jdbc.queryForObject("SELECT epic_number FROM pf_epic WHERE id='earlier'", Long::class.java)).isEqualTo(1L)
        assertThat(jdbc.queryForObject("SELECT epic_number FROM pf_epic WHERE id='later'", Long::class.java)).isEqualTo(2L)
        insert("new", "pvdd", "2026-09-03T00:00:00Z")
        assertThat(jdbc.queryForObject("SELECT epic_number FROM pf_epic WHERE id='new'", Long::class.java)).isEqualTo(3L)
        jdbc.update("DELETE FROM pf_epic WHERE id='new'")
        insert("next", "hkh", "2026-09-04T00:00:00Z")
        assertThat(jdbc.queryForObject("SELECT epic_number FROM pf_epic WHERE id='next'", Long::class.java)).isEqualTo(4L)
    }

    @Test
    fun `JdbcTemplate bindt Instant als PostgreSQL timestamp`() {
        val database = "productfactory_instant_binding"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()
        val jdbc = InstantAwareJdbcTemplate(
            DriverManagerDataSource(url, postgres.username, postgres.password),
        )
        val now = Instant.parse("2026-08-26T16:30:00Z")

        assertThat(
            jdbc.update(
                "INSERT INTO environment_metadata(metadata_key,metadata_value,updated_at) VALUES (?,?,?)",
                "instant.binding",
                "works",
                now,
            ),
        ).isEqualTo(1)
        assertThat(
            jdbc.queryForObject(
                "SELECT metadata_value FROM environment_metadata WHERE metadata_key=? AND updated_at<=?",
                String::class.java,
                "instant.binding",
                now,
            ),
        ).isEqualTo("works")
    }

    @Test
    fun `epicverwijdering migreert vanaf vorige release met behoud van berichten`() {
        val database = "productfactory_advisor_images"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("38").load().migrate()
        val jdbc = InstantAwareJdbcTemplate(DriverManagerDataSource(url, postgres.username, postgres.password))
        jdbc.update("INSERT INTO pf_product(product_id,name,status,created_at,updated_at,updated_by_type,updated_by_id,version) VALUES ('old-product','Bestaand','ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'SYSTEM','test',1)")
        jdbc.update("INSERT INTO pf_user_account(user_id,normalized_email,created_at,updated_at) VALUES ('old-user','old@example.test',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)")
        jdbc.update("INSERT INTO pf_product_conversation(conversation_id,product_id,title,created_by,status,created_at,updated_at,version) VALUES ('old-chat','old-product','Bestaand gesprek','old-user','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1)")
        jdbc.update("INSERT INTO pf_product_conversation_message(message_id,conversation_id,sequence_number,sender,message_text,created_at,idempotency_key) VALUES ('old-message','old-chat',1,'USER','Bewaar mijn vraag',CURRENT_TIMESTAMP,'old-message-key')")
        val result = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()
        assertThat(result.migrationsExecuted).isEqualTo(7)
        assertThat(jdbc.queryForObject("SELECT message_text FROM pf_product_conversation_message WHERE message_id='old-message'", String::class.java)).isEqualTo("Bewaar mijn vraag")
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM pf_advisor_image", Long::class.java)).isZero()
        assertThat(jdbc.queryForObject("SELECT dispatching_enabled FROM pf_product WHERE product_id='old-product'", Boolean::class.java)).isTrue()
    }

    @Test
    fun `lege PostgreSQL database migreert vanaf nul`() {
        val result = Flyway.configure()
            .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            .cleanDisabled(true)
            .load()
            .migrate()

        assertThat(result.migrationsExecuted).isEqualTo(45)
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT version FROM flyway_schema_history WHERE success = TRUE").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("1")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("2")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("3")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("4")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("5")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("6")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("7")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("8")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("9")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("10")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("11")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("12")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("13")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("14")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("15")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("16")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("17")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("18")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("19")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("20")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("21")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("22")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("23")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("24")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("25")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("26")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("27")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("28")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("29")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("30")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("31")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("32")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("33")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("34")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("35")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("36")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("37")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("38")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("39")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("40")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("41")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("42")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("43")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("44")
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("45")
                    assertThat(rows.next()).isFalse()
                }
            }
        }
    }

    @Test
    fun `custom format backup kan echt worden teruggezet`() {
        val sourceDatabase = "productfactory_backup_source"
        createDatabase(sourceDatabase)
        val sourceUrl = databaseUrl(sourceDatabase)
        Flyway.configure()
            .dataSource(sourceUrl, postgres.username, postgres.password)
            .cleanDisabled(true)
            .load()
            .migrate()

        DriverManager.getConnection(sourceUrl, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO environment_metadata (metadata_key, metadata_value, updated_at) " +
                        "VALUES ('backup.marker', 'present', TIMESTAMPTZ '1970-01-01 00:00:00+00')",
                )
            }
        }

        assertThat(
            postgres.execInContainer(
                "pg_dump",
                "--format=custom",
                "--no-owner",
                "--no-privileges",
                "--username=${postgres.username}",
                "--dbname=$sourceDatabase",
                "--file=/tmp/productfactory.dump",
            ).exitCode,
        ).isZero()
        assertThat(postgres.execInContainer("pg_restore", "--list", "/tmp/productfactory.dump").exitCode).isZero()
        assertThat(postgres.execInContainer("sha256sum", "/tmp/productfactory.dump").exitCode).isZero()

        createDatabase("productfactory_restore")
        assertThat(
            postgres.execInContainer(
                "pg_restore",
                "--no-owner",
                "--no-privileges",
                "--username=${postgres.username}",
                "--dbname=productfactory_restore",
                "/tmp/productfactory.dump",
            ).exitCode,
        ).isZero()

        DriverManager.getConnection(
            databaseUrl("productfactory_restore"),
            postgres.username,
            postgres.password,
        ).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT metadata_value FROM environment_metadata WHERE metadata_key = 'backup.marker'",
                ).use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("present")
                }
                statement.executeQuery(
                    "SELECT version FROM flyway_schema_history WHERE success = TRUE ORDER BY installed_rank DESC LIMIT 1",
                ).use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("45")
                }
            }
        }
    }

    @Test
    fun `planning release migreert voorwaarts naar kwaliteit en dispatcher`() {
        val database = "productfactory_upgrade_v8"
        createDatabase(database)
        val url = databaseUrl(database)
        val old = Flyway.configure().dataSource(url, postgres.username, postgres.password).target("8").load().migrate()
        assertThat(old.targetSchemaVersion.toString()).isEqualTo("8")

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()
        assertThat(upgraded.migrationsExecuted).isEqualTo(37)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM pf_quality_process_session").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
                statement.executeQuery("SELECT COUNT(*) FROM pf_delivery_attempt").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
                statement.executeQuery("SELECT COUNT(*) FROM pf_schedule_run").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
            }
        }
    }

    @Test
    fun `kwaliteitsrelease migreert voorwaarts naar dispatcher`() {
        val database = "productfactory_upgrade_v9"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("9").load().migrate()

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()
        assertThat(upgraded.migrationsExecuted).isEqualTo(36)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM pf_dispatcher_process_session").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
                statement.executeQuery("SELECT COUNT(*) FROM pf_schedule_run").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
            }
        }
    }

    @Test
    fun `dispatcherrelease migreert voorwaarts naar scheduler`() {
        val database = "productfactory_upgrade_v10"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("10").load().migrate()

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()

        assertThat(upgraded.migrationsExecuted).isEqualTo(35)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM pf_schedule_run").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getLong(1)).isZero()
                }
            }
        }
    }

    @Test
    fun `schedulerrelease canonicaliseert bestaande Codex defaults`() {
        val database = "productfactory_upgrade_v11"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("11").load().migrate()
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    "INSERT INTO pf_ai_job_definition(job_key,display_name,default_provider,default_model,default_enabled) " +
                        "VALUES ('PRODUCT_DESIGN.CREATE_EPIC','Epic ontwerpen','CODEX','gpt-5.6',TRUE)",
                )
            }
        }

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()

        assertThat(upgraded.migrationsExecuted).isEqualTo(34)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT default_model FROM pf_ai_job_definition WHERE job_key='PRODUCT_DESIGN.CREATE_EPIC'",
                ).use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("gpt-5.6-sol")
                }
            }
        }
    }

    @Test
    fun `bestaande beschikbare epic wordt na readinessmigratie eerst onderzoekswerk`() {
        val database = "productfactory_upgrade_v12_epic"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("12").load().migrate()
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """INSERT INTO pf_product(product_id,name,status,dispatching_enabled,created_at,updated_at,updated_by_type,updated_by_id,version)
                        VALUES ('migration-product','Migration product','ACTIVE',FALSE,NOW(),NOW(),'SYSTEM','migration',1)""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_epic(id,product_id,current_version,status,created_at,updated_at)
                        VALUES ('00000000-0000-0000-0000-000000000013','migration-product',1,'AVAILABLE',NOW(),NOW())""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_epic_version(epic_id,version,title,summary,problem,solution,direction_references_json,ux_design,
                        acceptance_criteria_json,slicability_rationale,source_references_json,status,actor_type,actor_id,created_at,supersedes_version)
                        VALUES ('00000000-0000-0000-0000-000000000013',1,'Bestaande epic','Bestaande epic zonder readiness.',
                        'Het onderzoek ontbreekt nog volledig.','Werk de oplossing later volledig uit.','[]',NULL,'["Onderzoek is compleet."]',
                        'De epic wordt pas na onderzoek gesliced.','[]','AVAILABLE','SYSTEM','migration',NOW(),NULL)""".trimIndent(),
                )
            }
        }

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()

        assertThat(upgraded.migrationsExecuted).isEqualTo(33)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    """SELECT status,research_sources_json,readiness_json,ux_artifacts_json,ux_screens_json FROM pf_epic_version
                        WHERE epic_id='00000000-0000-0000-0000-000000000013' AND version=1""".trimIndent(),
                ).use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("NEEDS_RESEARCH")
                    assertThat(rows.getString(2)).isEqualTo("[]")
                    assertThat(rows.getString(3)).contains("nog niet opnieuw op gereedheid beoordeeld")
                    assertThat(rows.getString(4)).isEqualTo("[]")
                    assertThat(rows.getString(5)).isEqualTo("[]")
                }
            }
        }
    }

    @Test
    fun `approvalmigratie bewaart bestaande epic UX per bestaande story en voegt vrije verfijning toe`() {
        val database = "productfactory_upgrade_v13_approval"
        createDatabase(database)
        val url = databaseUrl(database)
        Flyway.configure().dataSource(url, postgres.username, postgres.password).target("13").load().migrate()
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate(
                    """INSERT INTO pf_product(product_id,name,status,dispatching_enabled,created_at,updated_at,updated_by_type,updated_by_id,version)
                        VALUES ('approval-product','Approval product','ACTIVE',FALSE,NOW(),NOW(),'SYSTEM','migration',1)""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_epic(id,product_id,current_version,status,created_at,updated_at)
                        VALUES ('00000000-0000-0000-0000-000000000014','approval-product',1,'ACTIVE',NOW(),NOW())""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_epic_version(epic_id,version,title,summary,problem,solution,direction_references_json,ux_design,
                        acceptance_criteria_json,slicability_rationale,source_references_json,status,actor_type,actor_id,created_at,
                        research_sources_json,readiness_json,ux_artifacts_json)
                        VALUES ('00000000-0000-0000-0000-000000000014',1,'Bestaande UX','Een bestaande epic met UX.',
                        'Het oude gedrag moet blijven werken.','Toon een complete route.','[]','Richtinggevend ontwerp.','["De route werkt."]',
                        'Eén route.','[]','ACTIVE','SYSTEM','migration',NOW(),'[]',
                        '{"readyForPlanning":true,"requiresExternalData":false,"unmetConditions":[],"openQuestions":[]}',
                        '[{"name":"main.png","mediaType":"image/png","uri":"/artifact/main"}]')""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_story(id,product_id,epic_id,epic_version,type,status,current_version,sequence_number,priority_reason,
                        bug_link_confirmed,created_at,updated_at) VALUES ('00000000-0000-0000-0000-000000000114','approval-product',
                        '00000000-0000-0000-0000-000000000014',1,'PRODUCT_STORY','TODO',1,1,'Eerste waarde',FALSE,NOW(),NOW())""".trimIndent(),
                )
                statement.executeUpdate(
                    """INSERT INTO pf_story_version(story_id,version,title,summary,content,acceptance_criteria_json,ux_design,
                        dependencies_json,source_references_json,created_at) VALUES ('00000000-0000-0000-0000-000000000114',1,
                        'Bestaande story','Bestaande story met epic UX.','Bouw de route.','["De route werkt."]','Richtinggevend ontwerp.','[]','[]',NOW())""".trimIndent(),
                )
            }
        }

        val upgraded = Flyway.configure().dataSource(url, postgres.username, postgres.password).load().migrate()

        assertThat(upgraded.migrationsExecuted).isEqualTo(32)
        DriverManager.getConnection(url, postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT epic_approval_mode FROM pf_product WHERE product_id='approval-product'").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).isEqualTo("AUTOMATIC")
                }
                statement.executeQuery("SELECT ux_artifacts_json FROM pf_story_version WHERE story_id='00000000-0000-0000-0000-000000000114'").use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getString(1)).contains("main.png")
                }
                statement.executeUpdate(
                    "UPDATE pf_epic SET status='AWAITING_APPROVAL',refinement_reason='Meer UX nodig' WHERE id='00000000-0000-0000-0000-000000000014'",
                )
            }
        }
    }

    private fun createDatabase(name: String) {
        DriverManager.getConnection(databaseUrl("postgres"), postgres.username, postgres.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE DATABASE $name")
            }
        }
    }

    private fun databaseUrl(name: String): String =
        postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$name")

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17.6-alpine")
            .withDatabaseName("productfactory_v2")
            .withUsername("productfactory_v2")
            .withPassword("test-only-password")
    }
}
