# Only the machines of the cluster may connect to the database and to Redis.
resource "aws_security_group" "data" {
  for_each    = { database = 5432, redis = 6379 }
  name        = "${var.name}-${each.key}"
  description = "Port ${each.value} from the cluster"
  vpc_id      = aws_vpc.main.id
}

resource "aws_vpc_security_group_ingress_rule" "from_cluster" {
  for_each                     = { database = 5432, redis = 6379 }
  security_group_id            = aws_security_group.data[each.key].id
  referenced_security_group_id = aws_eks_cluster.main.vpc_config[0].cluster_security_group_id
  ip_protocol                  = "tcp"
  from_port                    = each.value
  to_port                      = each.value
}

resource "aws_db_subnet_group" "main" {
  name       = var.name
  subnet_ids = aws_subnet.data[*].id
}

# One server with two databases. db/setup.sql creates them and their four users, once.
resource "aws_db_instance" "main" {
  identifier     = var.name
  engine         = "postgres"
  engine_version = "18"
  instance_class = var.database_type

  allocated_storage     = 50
  max_allocated_storage = 500
  storage_type          = "gp3"
  storage_encrypted     = true

  username = "postgres"
  # AWS makes the password, keeps it in Secrets Manager and changes it every week. It never comes here.
  manage_master_user_password = true

  db_subnet_group_name   = aws_db_subnet_group.main.name
  vpc_security_group_ids = [aws_security_group.data["database"].id]
  publicly_accessible    = false

  # A second copy in another zone has every commit before the customer hears "done".
  multi_az = true
  # Back to any second of the last two weeks.
  backup_retention_period   = 14
  deletion_protection       = true
  skip_final_snapshot       = false
  final_snapshot_identifier = "${var.name}-final"
  copy_tags_to_snapshot     = true

  auto_minor_version_upgrade      = true
  performance_insights_enabled    = true
  enabled_cloudwatch_logs_exports = ["postgresql"]
}

resource "aws_elasticache_subnet_group" "main" {
  name       = var.name
  subnet_ids = aws_subnet.data[*].id
}

# The second copy keeps the list of ended tokens when a machine fails.
resource "aws_elasticache_replication_group" "main" {
  replication_group_id = var.name
  description          = "Limits and ended tokens"
  engine               = "valkey"
  engine_version       = "8.0"
  node_type            = var.redis_type

  num_cache_clusters         = 2
  automatic_failover_enabled = true
  multi_az_enabled           = true

  subnet_group_name  = aws_elasticache_subnet_group.main.name
  security_group_ids = [aws_security_group.data["redis"].id]

  at_rest_encryption_enabled = true
  transit_encryption_enabled = true
  auth_token_wo              = var.redis_password
  auth_token_wo_version      = var.redis_password_version
}
